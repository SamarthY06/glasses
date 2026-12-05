package dev.openvalet.glasses.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Executes reducer effects (PLAN §3.2). The only class that calls ports. Every effect is launched, so the
 * orchestrator loop never suspends on an upload, an utterance or a recognizer.
 *
 * Confinement: [run], [observe], [afterReduce] and every coroutine launched here run on [scope]'s
 * dispatcher, which is the orchestrator's single-threaded dispatcher. No locks are needed.
 */
class TurnRunner(
    private val deps: SessionDeps,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val log: Logger,
    private val send: (SessionEvent) -> Unit,
    private val timelines: MutableStateFlow<List<TimelineSnapshot>> = MutableStateFlow(emptyList()),
) {
    private var turn: Turn? = null
    private val alone = ArrayDeque<String>()
    private var aloneJob: Job? = null
    private val recent = LinkedHashMap<String, TurnTimeline>()

    private inner class Turn(val id: String, val cfg: SessionConfig) {
        val job = SupervisorJob(scope.coroutineContext[Job])
        val turnScope = CoroutineScope(scope.coroutineContext + job)
        val queue = SpeechQueue(clock::elapsedMs)
        val wake = Channel<Unit>(Channel.CONFLATED)
        val timeline = TurnTimeline(id, clock).also { remember(it) }
        var route: RouteHandle? = null
        var frameSource: FrameSource? = null
        var frameFailed = false
        var capturedAtMs: Long? = null
        var current: SpeechItem? = null
        var utterance: Job? = null
        var confirmJob: Job? = null
        var expected: Int? = null
        var drainedSent = false

        fun poke() {
            wake.trySend(Unit)
        }

        fun closeRoute() {
            val r = route ?: return
            route = null
            runCatching { r.close() }.onFailure { log.w(TAG, "route close failed", it) }
        }
    }

    fun run(effect: SessionEffect, cfg: SessionConfig) {
        when (effect) {
            is SessionEffect.BeginTurn -> begin(effect.turnId, cfg)
            is SessionEffect.FinishListening -> if (turn?.id == effect.turnId) deps.stt.finish()
            is SessionEffect.SendAsk -> sendAsk(effect)
            is SessionEffect.EnqueueSpeech -> turnFor(effect.turnId)?.let {
                it.queue.add(effect.index, effect.text)
                it.poke()
            }
            is SessionEffect.ExpectChunks -> turnFor(effect.turnId)?.let {
                if (effect.chunks == 0 && effect.fallbackText.isNotBlank()) it.queue.addSystem(effect.fallbackText)
                it.expected = effect.chunks
                it.queue.expect(effect.chunks)
                it.poke()
            }
            is SessionEffect.ListenForConfirm -> listenForConfirm(effect)
            is SessionEffect.StopConfirmListening -> turnFor(effect.turnId)?.let {
                it.confirmJob?.cancel()
                it.confirmJob = null
                resume(it)
            }
            is SessionEffect.SendAnswer -> {
                deps.adapter.answer(effect.turnId, effect.questionId, effect.text, effect.approved)
                turnFor(effect.turnId)?.let(::resume)
            }
            is SessionEffect.Speak -> speakSystem(effect.text)
            is SessionEffect.Earcon -> deps.speech.earcon(effect.kind)
            is SessionEffect.CancelTurn -> cancelTurn(effect.turnId, effect.notifyAdapter)
            is SessionEffect.StartReplyTimer -> turnFor(effect.turnId)?.let {
                it.turnScope.launch {
                    delay(effect.ms)
                    send(SessionEvent.ReplyTimeout(effect.turnId))
                }
            }
            is SessionEffect.SendReset -> deps.adapter.reset(effect.hard)
        }
    }

    /** Timeline marks for events, before effects run. */
    fun observe(e: SessionEvent) {
        when (e) {
            is SessionEvent.RouteReady -> mark(e.turnId, TurnMark.ROUTE_READY)
            is SessionEvent.SttFinal -> mark(e.turnId, TurnMark.STT_FINAL)
            is SessionEvent.Adapter -> when (val ev = e.event) {
                is AdapterEvent.Acked -> mark(ev.turnId, TurnMark.ACKED)
                is AdapterEvent.Status -> if (ev.state == TurnState.STARTED) mark(ev.turnId, TurnMark.STARTED)
                is AdapterEvent.Speak -> mark(ev.turnId, TurnMark.FIRST_SPEAK)
                is AdapterEvent.Confirm -> mark(ev.turnId, TurnMark.CONFIRM)
                is AdapterEvent.Reply -> {
                    mark(ev.turnId, TurnMark.REPLY)
                    finish(ev.turnId, if (ev.interrupted) "interrupted" else "replied")
                }
                is AdapterEvent.Failed -> ev.turnId?.let { finish(it, ev.code) }
                else -> Unit
            }
            else -> Unit
        }
    }

    /** After a terminal adapter event has been reduced, tell the gateway it was handled. */
    fun afterReduce(e: SessionEvent) {
        if (e !is SessionEvent.Adapter) return
        when (val ev = e.event) {
            is AdapterEvent.Reply -> deps.adapter.consumed(ev.turnId)
            is AdapterEvent.Failed -> ev.turnId?.let(deps.adapter::consumed)
            else -> Unit
        }
    }

    /** Stop everything (session stopped). */
    fun shutdown() {
        turn?.let { cancelTurn(it.id, notifyAdapter = false) }
        stopAlone()
    }

    // ---------------------------------------------------------------- turn start

    private fun begin(id: String, cfg: SessionConfig) {
        turn?.let { cancelTurn(it.id, notifyAdapter = false) }
        stopAlone()
        val t = Turn(id, cfg)
        turn = t
        t.frameSource = try {
            deps.frames.select()
        } catch (e: Exception) {
            log.w(TAG, "frame source selection failed", e)
            null
        }
        t.turnScope.launch { speaker(t) }
        t.turnScope.launch { listen(t) }
        t.frameSource?.let { src -> t.turnScope.launch { captureAndUpload(t, src) } }
        if (deps.adapter.link.value !is LinkStatus.Connected) deps.adapter.connectNow()
    }

    private suspend fun listen(t: Turn) {
        var finalSent = false
        var lastPartial = ""
        try {
            val handle = deps.route.acquireInput()
            t.route = handle
            send(SessionEvent.RouteReady(t.id, handle.kind))
            deps.stt.listen(t.cfg.language, t.cfg.sttMaxMs).collect { r ->
                when (r) {
                    is SttResult.Partial -> {
                        lastPartial = r.text
                        send(SessionEvent.SttPartial(t.id, r.text))
                    }
                    is SttResult.Final -> if (!finalSent) {
                        finalSent = true
                        send(SessionEvent.SttFinal(t.id, r.text, r.confidence))
                    }
                }
            }
            if (!finalSent) {
                finalSent = true
                send(SessionEvent.SttFinal(t.id, lastPartial, null))
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: SttException) {
            log.w(TAG, "speech recognition failed: ${e.kind}")
            if (!finalSent) send(SessionEvent.SttFailed(t.id, e.kind))
        } catch (e: Exception) {
            log.w(TAG, "speech recognition crashed", e)
            if (!finalSent) send(SessionEvent.SttFailed(t.id, SttErrorKind.OTHER))
        } finally {
            t.closeRoute()
        }
    }

    private suspend fun captureAndUpload(t: Turn, src: FrameSource) {
        try {
            val frame = src.capture()
            if (frame == null) {
                t.frameFailed = true
                send(SessionEvent.FrameCaptured(t.id, null))
                return
            }
            t.capturedAtMs = frame.capturedAtMs
            t.timeline.mark(TurnMark.FRAME_CAPTURED)
            publish()
            send(SessionEvent.FrameCaptured(t.id, frame.source))
            deps.adapter.uploadFrame(t.id, frame)
            t.timeline.mark(TurnMark.FRAME_UPLOADED)
            publish()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // The gateway keeps the bytes and re-PUTs them after a reconnect; the ask is never delayed.
            log.w(TAG, "frame capture/upload failed: ${e.javaClass.simpleName}")
        }
    }

    private fun sendAsk(e: SessionEffect.SendAsk) {
        val t = turnFor(e.turnId) ?: return
        t.closeRoute()
        t.turnScope.launch {
            val request = AskRequest(
                turnId = t.id,
                text = e.text,
                hasFrame = t.frameSource != null && !t.frameFailed,
                frameCapturedAtMs = t.capturedAtMs,
                languageTag = t.cfg.language,
                sttConfidence = e.confidence,
            )
            try {
                deps.adapter.ask(request)
                t.timeline.mark(TurnMark.ASK_SENT)
                publish()
            } catch (c: CancellationException) {
                throw c
            } catch (ex: Exception) {
                log.w(TAG, "ask failed: ${ex.message}")
                send(SessionEvent.AskFailed(t.id, ex.message ?: ex.javaClass.simpleName))
            }
        }
    }

    // ---------------------------------------------------------------- speech

    private suspend fun speaker(t: Turn) {
        while (t.turnScope.isActive) {
            val item = t.queue.next()
            if (item != null) {
                t.current = item
                if (t.timeline.mark(TurnMark.FIRST_AUDIBLE)) publish()
                val u = t.turnScope.launch {
                    try {
                        if (!deps.speech.speak(item.text)) log.w(TAG, "text-to-speech failed for a chunk")
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        log.w(TAG, "text-to-speech crashed", e)
                    }
                }
                t.utterance = u
                u.join()
                t.utterance = null
                t.current = null
                continue
            }
            checkDrained(t)
            val wait = t.queue.msUntilGapSkip()
            if (wait != null) {
                withTimeoutOrNull(wait.coerceAtLeast(1)) { t.wake.receive() }
            } else {
                t.wake.receive()
            }
        }
    }

    private fun checkDrained(t: Turn) {
        val n = t.expected ?: return
        if (t.drainedSent || t.current != null || t.queue.paused) return
        if (!t.queue.isEmpty() || t.queue.spokenThrough() < n) return
        t.drainedSent = true
        t.timeline.mark(TurnMark.DRAINED)
        publish()
        send(SessionEvent.SpeechDrained(t.id))
    }

    private fun resume(t: Turn) {
        t.queue.paused = false
        t.poke()
    }

    private fun speakSystem(text: String) {
        val t = turn
        if (t != null && t.job.isActive) {
            t.queue.addSystem(text)
            t.poke()
            return
        }
        alone.addLast(text)
        if (aloneJob?.isActive == true) return
        aloneJob = scope.launch {
            while (alone.isNotEmpty()) {
                val line = alone.removeFirst()
                try {
                    deps.speech.speak(line)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    log.w(TAG, "text-to-speech crashed", e)
                }
            }
        }
    }

    private fun stopAlone() {
        alone.clear()
        aloneJob?.cancel()
        aloneJob = null
    }

    // ---------------------------------------------------------------- confirm

    private fun listenForConfirm(e: SessionEffect.ListenForConfirm) {
        val t = turnFor(e.turnId) ?: return
        val cur = t.current
        val u = t.utterance
        if (cur != null && u != null && u.isActive) {
            t.queue.requeueHead(cur)
            u.cancel()
        }
        t.queue.paused = true
        t.confirmJob?.cancel()
        t.confirmJob = t.turnScope.launch {
            val deadline = clock.elapsedMs() + e.listenMs
            if (e.prompt.isNotBlank() && e.listenMs > 0) {
                try {
                    withTimeoutOrNull(e.listenMs) { deps.speech.speak(e.prompt) }
                } catch (c: CancellationException) {
                    throw c
                } catch (ex: Exception) {
                    log.w(TAG, "confirm prompt failed", ex)
                }
            }
            val heard = hear(t, deadline)
            if (heard.isNullOrBlank()) {
                send(SessionEvent.ConfirmSilent(t.id, e.questionId))
            } else {
                send(SessionEvent.ConfirmHeard(t.id, e.questionId, heard))
            }
        }
    }

    /** Listens until [deadline] (Clock.elapsedMs) and returns what was heard, or null. */
    private suspend fun hear(t: Turn, deadline: Long): String? {
        val budget = deadline - clock.elapsedMs()
        if (budget <= 0) return null
        deps.speech.earcon(Earcon.LISTEN)
        var finalText: String? = null
        var last: String? = null
        var handle: RouteHandle? = null
        try {
            handle = withTimeoutOrNull(budget) { deps.route.acquireInput() } ?: return null
            val left = deadline - clock.elapsedMs()
            if (left <= 0) return null
            coroutineScope {
                val stopper = launch {
                    delay(left)
                    deps.stt.finish()
                }
                withTimeoutOrNull(left + FINISH_GRACE_MS) {
                    deps.stt.listen(t.cfg.language, left).collect { r ->
                        when (r) {
                            is SttResult.Partial -> last = r.text
                            is SttResult.Final -> finalText = r.text
                        }
                    }
                }
                stopper.cancel()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: SttException) {
            log.w(TAG, "confirm recognition failed: ${e.kind}")
        } catch (e: Exception) {
            log.w(TAG, "confirm recognition crashed", e)
        } finally {
            handle?.let { runCatching { it.close() } }
        }
        return finalText?.takeIf { it.isNotBlank() } ?: last
    }

    // ---------------------------------------------------------------- cancel + bookkeeping

    private fun cancelTurn(id: String, notifyAdapter: Boolean) {
        if (notifyAdapter) deps.adapter.cancel(id)
        val t = turn
        if (t == null || t.id != id) return
        turn = null
        t.closeRoute()
        t.job.cancel()
        t.turnScope.cancel()
        t.timeline.finish(if (notifyAdapter) "cancelled" else t.timeline.outcome ?: "ended")
        publish()
    }

    private fun turnFor(id: String): Turn? = turn?.takeIf { it.id == id && it.job.isActive }

    private fun remember(tl: TurnTimeline) {
        recent[tl.turnId] = tl
        while (recent.size > MAX_TIMELINES) recent.remove(recent.keys.first())
        publish()
    }

    private fun mark(turnId: String, m: TurnMark) {
        if (recent[turnId]?.mark(m) == true) publish()
    }

    private fun finish(turnId: String, outcome: String) {
        recent[turnId]?.let {
            it.finish(outcome)
            publish()
        }
    }

    private fun publish() {
        timelines.value = recent.values.map { it.snapshot() }.reversed()
    }

    private companion object {
        const val TAG = "TurnRunner"
        const val FINISH_GRACE_MS = 1_000L
        const val MAX_TIMELINES = 20
    }
}
