package dev.openvalet.glasses.net

import android.os.Build
import dev.openvalet.glasses.BuildConfig
import dev.openvalet.glasses.core.AdapterEvent
import dev.openvalet.glasses.core.AdapterGateway
import dev.openvalet.glasses.core.AdapterUnavailableException
import dev.openvalet.glasses.core.AskRequest
import dev.openvalet.glasses.core.Backoff
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DisconnectReason
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.settings.AdapterEndpoint
import dev.openvalet.glasses.settings.GlassesSettings
import dev.openvalet.glasses.settings.SettingsRepository
import dev.openvalet.glasses.settings.TokenStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Timing and size knobs of [AdapterClient]; tests shorten them. */
data class AdapterClientConfig(
    val ackTimeoutMs: Long = 3_000,
    val askLinkWaitMs: Long = 5_000,
    val welcomeTimeoutMs: Long = 10_000,
    val healthyResetMs: Long = 30_000,
    val lockoutRetryMs: Long = 60_000,
    val probeTimeoutMs: Long = 1_000,
    val reprobeAfterFailures: Int = 3,
    val keptFrames: Int = 2,
    val finishedMemory: Int = 200,
)

/**
 * The phone's side of the Glasses protocol (PROTOCOL §2–§8): one authenticated WebSocket with hello/resume,
 * seq tracking and replay, idempotent asks with ack resend, frame PUTs with byte-exact retries, terminal
 * de-duplication and re-emission until consumed, close-code handling and reconnect backoff.
 *
 * Internals are an actor: every state change happens in one coroutine on a single-threaded dispatcher
 * that drains [inbox]; OkHttp callbacks and public methods only post messages.
 */
class AdapterClient(
    private val http: HttpClients,
    private val settings: StateFlow<GlassesSettings>,
    private val deviceId: suspend () -> String,
    private val hasToken: suspend () -> Boolean,
    private val networkAvailable: StateFlow<Boolean>,
    private val deviceName: String,
    private val appVersion: String,
    dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
    private val config: AdapterClientConfig = AdapterClientConfig(),
    private val backoff: Backoff = Backoff(),
) : AdapterGateway {

    constructor(
        http: HttpClients,
        settings: SettingsRepository,
        tokens: TokenStore,
        network: NetworkMonitor,
        dispatchers: DispatcherProvider,
        clock: Clock,
        log: Logger,
    ) : this(
        http = http,
        settings = settings.settings,
        deviceId = settings::deviceId,
        hasToken = { tokens.load() != null },
        networkAvailable = network.available,
        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(64).ifEmpty { "Android" },
        appVersion = BuildConfig.VERSION_NAME,
        dispatchers = dispatchers,
        clock = clock,
        log = log,
    )

    private val _link = MutableStateFlow<LinkStatus>(LinkStatus.Unpaired)
    override val link: StateFlow<LinkStatus> = _link.asStateFlow()

    private val _events = MutableSharedFlow<AdapterEvent>(replay = 0, extraBufferCapacity = 256)
    override val events: SharedFlow<AdapterEvent> = _events.asSharedFlow()

    private val serial = dispatchers.io.limitedParallelism(1)
    private val inbox = Channel<Msg>(Channel.UNLIMITED)
    private val lifecycle = Any()
    @Volatile private var running = false
    @Volatile private var actorJob: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var baseUrl: String? = null

    // ---- actor state (touched only inside the actor) ----
    private lateinit var actor: CoroutineScope
    private var phase = Phase.IDLE
    private var gen = 0
    private var closedGen = -1
    private var host: String? = null
    private var endpoint: AdapterEndpoint? = null
    private var device: String? = null
    private var sessionId: String? = null
    private var lastSeq = 0L
    private var halted: DisconnectReason? = null
    private var unauthorized = 0
    private var networkFailures = 0
    private val pending = LinkedHashMap<String, PendingAsk>()
    private val terminals = LinkedHashMap<String, AdapterEvent>()
    private val finished = LinkedHashSet<String>()
    private val pendingCancels = LinkedHashSet<String>()
    private var pendingReset: Boolean? = null
    private var retryJob: Job? = null
    private var welcomeJob: Job? = null
    private var healthyJob: Job? = null

    // ---- frames: shared with uploadFrame callers, guarded by [frames] ----
    private val frames = LinkedHashMap<String, KeptFrame>()

    private enum class Phase { IDLE, PREPARING, OPENING, AWAIT_WELCOME, READY, WAITING, HALTED }

    private class PendingAsk(val req: AskRequest) {
        var sentGen = -1
        var acked = false
        var ackResentGen = -1
        val waiters = mutableListOf<CompletableDeferred<Unit>>()
    }

    private class KeptFrame(val frame: EncodedFrame) {
        @Volatile var uploaded = false
    }

    private sealed interface Msg {
        data object Boot : Msg
        data object Halt : Msg
        data object ConnectNow : Msg
        data object Retry : Msg
        data object NetworkUp : Msg
        data object EndpointChanged : Msg
        data object Resubscribed : Msg
        data class Prepared(val gen: Int, val host: String?, val device: String?, val unpaired: Boolean) : Msg
        data class WsOpen(val gen: Int) : Msg
        data class WsText(val gen: Int, val text: String) : Msg
        data class WsClosed(
            val gen: Int,
            val code: Int,
            val reason: String?,
            val httpCode: Int?,
            val retryAfterS: Long? = null,
        ) : Msg
        data class WelcomeTimeout(val gen: Int) : Msg
        data class Healthy(val gen: Int) : Msg
        data class AckTimeout(val gen: Int, val turnId: String) : Msg
        data class Ask(val req: AskRequest, val done: CompletableDeferred<Unit>) : Msg
        data class AskTimedOut(val turnId: String) : Msg
        data class Cancel(val turnId: String) : Msg
        data class Answer(val turnId: String, val questionId: String, val text: String?, val approved: Boolean?) : Msg
        data class Reset(val hard: Boolean) : Msg
        data class Consumed(val turnId: String) : Msg
        data class FrameFailed(val turnId: String) : Msg
    }

    // ================================================================ public API

    override fun start(scope: CoroutineScope) {
        synchronized(lifecycle) {
            if (running) return
            running = true
            actorJob = scope.launch(serial) {
                actor = this
                launch {
                    settings.map { it.endpoint }.distinctUntilChanged().collect { post(Msg.EndpointChanged) }
                }
                launch {
                    networkAvailable.drop(1).filter { it }.collect { post(Msg.NetworkUp) }
                }
                launch {
                    _events.subscriptionCount.map { it > 0 }.distinctUntilChanged().filter { it }
                        .collect { post(Msg.Resubscribed) }
                }
                post(Msg.Boot)
                for (msg in inbox) {
                    try {
                        handle(msg)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        log.e(TAG, "adapter client failed on ${msg.javaClass.simpleName}", e)
                    }
                }
            }
        }
    }

    override fun stop() {
        synchronized(lifecycle) {
            if (!running) return
            running = false
            socket?.close(NORMAL_CLOSURE, "session stopped")
            socket = null
            inbox.trySend(Msg.Halt)
            actorJob?.cancel()
            actorJob = null
            _link.value = LinkStatus.Disconnected(DisconnectReason.SHUTDOWN, null)
        }
    }

    override fun consumed(turnId: String) {
        post(Msg.Consumed(turnId))
    }

    override fun connectNow() {
        post(Msg.ConnectNow)
    }

    override suspend fun uploadFrame(turnId: String, frame: EncodedFrame) {
        val kept = keepFrame(turnId, frame)
        val base = baseUrl ?: settings.value.endpoint?.let { ep -> ep.hosts.firstOrNull()?.let { httpBase(it, ep.port) } }
            ?: throw AdapterUnavailableException("Glasses is not paired with a Mac")
        try {
            putFrame(http.base, base, turnId, frame.jpeg)
            kept.uploaded = true
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            post(Msg.FrameFailed(turnId))
            throw e
        }
    }

    override suspend fun ask(request: AskRequest) {
        if (!running) throw AdapterUnavailableException("The Glasses session is not running")
        val done = CompletableDeferred<Unit>()
        post(Msg.Ask(request, done))
        val sent = withTimeoutOrNull(config.askLinkWaitMs) { done.await() }
        if (sent == null) {
            post(Msg.AskTimedOut(request.turnId))
            throw AdapterUnavailableException("No connection to the Glasses Adapter")
        }
    }

    override fun cancel(turnId: String) {
        post(Msg.Cancel(turnId))
    }

    override fun answer(turnId: String, questionId: String, text: String?, approved: Boolean?) {
        if (text == null && approved == null) return
        post(Msg.Answer(turnId, questionId, text, approved))
    }

    override fun reset(hard: Boolean) {
        post(Msg.Reset(hard))
    }

    private fun post(msg: Msg) {
        inbox.trySend(msg)
    }

    // ================================================================ actor

    private suspend fun handle(msg: Msg) {
        when (msg) {
            Msg.Boot -> if (phase == Phase.IDLE || phase == Phase.WAITING) connect()
            Msg.Halt -> halt()
            Msg.ConnectNow -> onConnectNow()
            Msg.Retry -> if (phase == Phase.WAITING) connect()
            Msg.NetworkUp -> if (phase == Phase.WAITING) connect()
            Msg.EndpointChanged -> onEndpointChanged()
            Msg.Resubscribed -> terminals.values.toList().forEach { _events.emit(it) }
            is Msg.Prepared -> onPrepared(msg)
            is Msg.WsOpen -> onOpen(msg.gen)
            is Msg.WsText -> if (msg.gen == gen) onText(msg.text)
            is Msg.WsClosed -> onClosed(msg)
            is Msg.WelcomeTimeout -> if (msg.gen == gen && phase == Phase.AWAIT_WELCOME) {
                log.w(TAG, "no welcome from the adapter; reconnecting")
                socket?.cancel()
                onClosed(Msg.WsClosed(gen, -1, "welcome timeout", null))
            }
            is Msg.Healthy -> if (msg.gen == gen && phase == Phase.READY) backoff.reset()
            is Msg.AckTimeout -> onAckTimeout(msg)
            is Msg.Ask -> onAsk(msg)
            is Msg.AskTimedOut -> pending[msg.turnId]?.let { p ->
                if (p.sentGen < 0) {
                    pending.remove(msg.turnId)
                    dropFrame(msg.turnId)
                }
            }
            is Msg.Cancel -> onCancel(msg.turnId)
            is Msg.Answer -> {
                if (phase == Phase.READY) {
                    sendNow(AnswerMsg(msg.turnId, msg.questionId, msg.text?.take(500), msg.approved))
                } else {
                    log.w(TAG, "answer dropped: not connected")
                }
            }
            is Msg.Reset -> {
                if (phase == Phase.READY) {
                    sendNow(ResetMsg(if (msg.hard) true else null))
                } else {
                    pendingReset = (pendingReset ?: false) || msg.hard
                    connect(ifIdleOnly = true)
                }
            }
            is Msg.Consumed -> terminals.remove(msg.turnId)
            is Msg.FrameFailed -> retryFrame(msg.turnId)
        }
    }

    // ---- connection lifecycle

    private fun connect(ifIdleOnly: Boolean = false) {
        if (ifIdleOnly && phase != Phase.WAITING && phase != Phase.IDLE) return
        if (phase == Phase.HALTED || !running) return
        retryJob?.cancel()
        val ep = settings.value.endpoint
        endpoint = ep
        if (ep == null || ep.hosts.isEmpty()) {
            phase = Phase.IDLE
            _link.value = LinkStatus.Unpaired
            return
        }
        phase = Phase.PREPARING
        _link.value = LinkStatus.Connecting
        val myGen = ++gen
        val cached = host?.takeIf { it in ep.hosts }
        actor.launch {
            val prepared = try {
                if (!hasToken()) {
                    Msg.Prepared(myGen, null, null, unpaired = true)
                } else {
                    val id = device ?: deviceId()
                    val chosen = cached ?: if (ep.hosts.size == 1) {
                        ep.hosts.first()
                    } else {
                        pickHost(ep.hosts, ep.port, config.probeTimeoutMs) {
                            health(http.base, it, ep.port, config.probeTimeoutMs) != null
                        }
                    }
                    Msg.Prepared(myGen, chosen, id, unpaired = false)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                log.w(TAG, "could not prepare the connection", e)
                Msg.Prepared(myGen, null, null, unpaired = false)
            }
            post(prepared)
        }
    }

    private fun onPrepared(m: Msg.Prepared) {
        if (m.gen != gen || phase != Phase.PREPARING) return
        if (m.unpaired) {
            phase = Phase.IDLE
            _link.value = LinkStatus.Unpaired
            return
        }
        val ep = endpoint
        if (m.host == null || m.device == null || ep == null) {
            networkFailures++
            scheduleRetry(DisconnectReason.NETWORK, backoff.next())
            return
        }
        host = m.host
        device = m.device
        baseUrl = httpBase(m.host, ep.port)
        phase = Phase.OPENING
        val request = Request.Builder().url(wsUrl(m.host, ep.port)).build()
        socket = http.ws.newWebSocket(request, Listener(m.gen))
    }

    private fun onOpen(g: Int) {
        if (g != gen || phase != Phase.OPENING) return
        val resume = sessionId?.let { ResumeInfo(it, lastSeq) }
        val hello = HelloMsg(
            deviceId = device ?: return,
            deviceName = deviceName,
            appVersion = appVersion,
            resume = resume,
        )
        phase = Phase.AWAIT_WELCOME
        sendNow(hello)
        welcomeJob?.cancel()
        welcomeJob = actor.launch {
            delay(config.welcomeTimeoutMs)
            post(Msg.WelcomeTimeout(g))
        }
    }

    private suspend fun onWelcome(w: WelcomeMsg) {
        welcomeJob?.cancel()
        val replayed = w.resume == "replayed" && w.sessionId == sessionId
        if (!replayed) lastSeq = 0
        sessionId = w.sessionId
        phase = Phase.READY
        unauthorized = 0
        networkFailures = 0
        val g = gen
        healthyJob?.cancel()
        healthyJob = actor.launch {
            delay(config.healthyResetMs)
            post(Msg.Healthy(g))
        }
        val backend = w.backend.toInfo()
        _link.value = LinkStatus.Connected(w.adapterVersion, backend, w.limits.turnTimeoutMs, w.limits.confirmWindowMs)
        _events.emit(AdapterEvent.Backend(backend))

        // Asks without a terminal message.
        val resendFrames = mutableSetOf<String>()
        for ((id, p) in pending.entries.toList()) {
            when {
                p.sentGen < 0 -> sendAsk(p)
                !replayed -> {
                    sendAsk(p)
                    if (p.req.hasFrame) resendFrames += id
                }
                !p.acked -> scheduleAckCheck(id)
            }
        }
        repostFrames(resendFrames)
        for (id in pendingCancels) sendNow(CancelMsg(id))
        pendingCancels.clear()
        pendingReset?.let { sendNow(ResetMsg(if (it) true else null)) }
        pendingReset = null
    }

    private fun onClosed(m: Msg.WsClosed) {
        if (m.gen != gen || m.gen == closedGen) return
        if (phase !in setOf(Phase.OPENING, Phase.AWAIT_WELCOME, Phase.READY)) return
        closedGen = m.gen
        socket = null
        welcomeJob?.cancel()
        healthyJob?.cancel()
        val wasReady = phase == Phase.READY
        log.i(TAG, "adapter link closed: code=${m.code} http=${m.httpCode} ready=$wasReady")
        when {
            m.httpCode == 401 -> {
                unauthorized++
                if (unauthorized >= 2) halt(DisconnectReason.AUTH) else scheduleRetry(DisconnectReason.AUTH, backoff.next())
            }
            m.httpCode == 429 -> {
                // auth lockout says 60 s; "too many devices" says a few seconds and is not a lockout
                val delayMs = m.retryAfterS?.let { (it * 1_000).coerceIn(1_000, config.lockoutRetryMs) }
                    ?: config.lockoutRetryMs
                val reason = if (delayMs < config.lockoutRetryMs) DisconnectReason.NETWORK else DisconnectReason.LOCKED_OUT
                scheduleRetry(reason, delayMs)
            }
            m.code == 4401 -> halt(DisconnectReason.AUTH)
            m.code == 4400 || m.code == 4426 -> halt(DisconnectReason.PROTOCOL)
            m.code == 4409 -> halt(DisconnectReason.SUPERSEDED)
            m.code == 1013 -> scheduleRetry(DisconnectReason.NETWORK, 0)
            m.code == 1003 || m.code == 1009 -> scheduleRetry(DisconnectReason.PROTOCOL, backoff.next())
            else -> {
                networkFailures++
                if (networkFailures >= config.reprobeAfterFailures) host = null
                scheduleRetry(DisconnectReason.NETWORK, backoff.next())
            }
        }
    }

    private fun scheduleRetry(reason: DisconnectReason, delayMs: Long) {
        phase = Phase.WAITING
        _link.value = LinkStatus.Disconnected(reason, delayMs)
        retryJob?.cancel()
        retryJob = actor.launch {
            if (delayMs > 0) delay(delayMs)
            post(Msg.Retry)
        }
    }

    /** Stop reconnecting until the user acts (re-pair, Talk) or the endpoint changes. */
    private fun halt(reason: DisconnectReason) {
        phase = Phase.HALTED
        halted = reason
        retryJob?.cancel()
        _link.value = LinkStatus.Disconnected(reason, null)
        failUnsent(AdapterUnavailableException("Glasses Adapter link stopped: $reason"))
    }

    /** Session stopped by the phone ([stop]). Keeps session/seq, kept frames and unconsumed terminals. */
    private fun halt() {
        gen++
        socket = null
        phase = Phase.IDLE
        retryJob?.cancel()
        welcomeJob?.cancel()
        healthyJob?.cancel()
        failUnsent(AdapterUnavailableException("The Glasses session stopped"))
    }

    private fun onConnectNow() {
        when (phase) {
            Phase.WAITING, Phase.IDLE -> connect()
            Phase.HALTED -> {
                if (halted == DisconnectReason.AUTH) unauthorized = 1
                halted = null
                phase = Phase.IDLE
                connect()
            }
            else -> Unit
        }
    }

    private fun onEndpointChanged() {
        val ep = settings.value.endpoint
        // The watcher's first emission (and repeats) carry the endpoint already in use: nothing to do.
        if (ep == endpoint && (ep == null || phase != Phase.IDLE)) return
        socket?.close(NORMAL_CLOSURE, "pairing changed")
        socket = null
        gen++
        host = null
        baseUrl = null
        halted = null
        unauthorized = 0
        networkFailures = 0
        backoff.reset()
        phase = Phase.IDLE
        connect()
    }

    // ---- messages

    private suspend fun onText(text: String) {
        val msg = decodeServer(text)
        if (msg == null) {
            log.d(TAG, "ignored an unknown or malformed adapter message")
            return
        }
        if (msg is WelcomeMsg) {
            if (phase == Phase.AWAIT_WELCOME) onWelcome(msg)
            return
        }
        if (phase != Phase.READY) return
        if (msg.seq > 0) {
            if (msg.seq <= lastSeq) return
            lastSeq = msg.seq
        }
        when (msg) {
            is AckMsg -> {
                pending[msg.turnId]?.acked = true
                _events.emit(AdapterEvent.Acked(msg.turnId, msg.duplicate))
            }
            is StatusMsg -> if (msg.turnId !in finished) {
                _events.emit(AdapterEvent.Status(msg.turnId, msg.state.toTurnState(), msg.tool, msg.text))
            }
            is SpeakMsg -> if (msg.turnId !in finished) {
                _events.emit(AdapterEvent.Speak(msg.turnId, msg.index, msg.text, msg.source.toSpeakSource()))
            }
            is ConfirmMsg -> if (msg.turnId !in finished) {
                _events.emit(
                    AdapterEvent.Confirm(
                        msg.turnId, msg.questionId, msg.prompt, msg.summary, msg.target, msg.expiresInMs,
                        clock.elapsedMs(),
                    ),
                )
            }
            is ConfirmClosedMsg -> if (msg.turnId !in finished) {
                _events.emit(AdapterEvent.ConfirmClosed(msg.turnId, msg.questionId, msg.outcome))
            }
            is ReplyMsg -> terminal(AdapterEvent.Reply(msg.turnId, msg.text, msg.chunks, msg.interrupted))
            is ErrorMsg -> {
                val failed = AdapterEvent.Failed(msg.turnId, msg.code, msg.message, msg.retryable, msg.agentKind)
                if (msg.turnId != null) terminal(failed) else _events.emit(failed)
            }
            is BackendStateMsg -> {
                val info = msg.backend.toInfo()
                val l = _link.value
                if (l is LinkStatus.Connected) _link.value = l.copy(backend = info)
                _events.emit(AdapterEvent.Backend(info))
            }
            is PongMsg, is WelcomeMsg -> Unit
        }
    }

    private suspend fun terminal(ev: AdapterEvent) {
        val id = ev.turnId ?: return
        if (id in finished) return
        remember(id)
        pending.remove(id)?.waiters?.forEach { it.complete(Unit) }
        dropFrame(id)
        terminals[id] = ev
        _events.emit(ev)
    }

    // ---- asks

    private fun onAsk(m: Msg.Ask) {
        val id = m.req.turnId
        if (id in finished) {
            m.done.complete(Unit)
            return
        }
        val p = pending.getOrPut(id) { PendingAsk(m.req) }
        p.waiters += m.done
        when (phase) {
            Phase.READY -> sendAsk(p)
            Phase.HALTED -> {
                pending.remove(id)
                dropFrame(id)
                m.done.completeExceptionally(AdapterUnavailableException("Glasses Adapter link stopped: $halted"))
            }
            else -> if (phase == Phase.WAITING || phase == Phase.IDLE) connect()
        }
    }

    private fun sendAsk(p: PendingAsk) {
        val r = p.req
        val msg = AskMsg(
            turnId = r.turnId,
            text = r.text.take(MAX_ASK_CHARS),
            hasFrame = r.hasFrame,
            frameCapturedAt = r.frameCapturedAtMs,
            lang = r.languageTag,
            sttConfidence = r.sttConfidence?.toDouble()?.coerceIn(0.0, 1.0),
        )
        if (!sendNow(msg)) return
        p.sentGen = gen
        p.waiters.forEach { it.complete(Unit) }
        p.waiters.clear()
        scheduleAckCheck(r.turnId)
    }

    private fun scheduleAckCheck(turnId: String) {
        val g = gen
        actor.launch {
            delay(config.ackTimeoutMs)
            post(Msg.AckTimeout(g, turnId))
        }
    }

    private fun onAckTimeout(m: Msg.AckTimeout) {
        if (m.gen != gen || phase != Phase.READY) return
        val p = pending[m.turnId] ?: return
        if (p.acked || p.ackResentGen == gen) return
        log.i(TAG, "no ack in ${config.ackTimeoutMs} ms; resending the ask once")
        p.ackResentGen = gen
        sendAsk(p)
    }

    private fun onCancel(turnId: String) {
        val p = pending.remove(turnId)
        p?.waiters?.forEach { it.completeExceptionally(AdapterUnavailableException("cancelled")) }
        dropFrame(turnId)
        terminals.remove(turnId)
        remember(turnId)
        if (phase == Phase.READY) {
            sendNow(CancelMsg(turnId))
        } else if (p != null && p.sentGen >= 0) {
            pendingCancels += turnId
        }
    }

    private fun failUnsent(e: Exception) {
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val (id, p) = it.next()
            if (p.sentGen < 0 && p.waiters.isNotEmpty()) {
                p.waiters.forEach { w -> w.completeExceptionally(e) }
                it.remove()
                dropFrame(id)
            }
        }
    }

    private fun remember(turnId: String) {
        finished.remove(turnId)
        finished.add(turnId)
        while (finished.size > config.finishedMemory) finished.remove(finished.first())
    }

    private fun sendNow(msg: ClientMessage): Boolean {
        val ws = socket ?: return false
        return ws.send(encodeClient(msg))
    }

    // ---- frames

    private fun keepFrame(turnId: String, frame: EncodedFrame): KeptFrame = synchronized(frames) {
        val kept = KeptFrame(frame)
        frames.remove(turnId)
        frames[turnId] = kept
        while (frames.size > config.keptFrames) frames.remove(frames.keys.first())
        kept
    }

    private fun dropFrame(turnId: String) {
        synchronized(frames) { frames.remove(turnId) }
    }

    /** Re-PUT the identical bytes of [force] turns and of every kept frame whose upload failed. */
    private fun repostFrames(force: Set<String>) {
        val base = baseUrl ?: return
        val todo = synchronized(frames) {
            frames.filter { (id, k) -> !k.uploaded || id in force }.toList()
        }
        for ((id, kept) in todo) {
            actor.launch {
                try {
                    putFrame(http.base, base, id, kept.frame.jpeg)
                    kept.uploaded = true
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    log.w(TAG, "frame re-upload failed: ${e.message}")
                }
            }
        }
    }

    /** After a failed PUT: retry the identical bytes a few times while the turn is still open. */
    private fun retryFrame(turnId: String) {
        actor.launch {
            for (wait in FRAME_RETRY_DELAYS_MS) {
                delay(wait)
                val kept = synchronized(frames) { frames[turnId] } ?: return@launch
                if (kept.uploaded) return@launch
                val base = baseUrl ?: continue
                try {
                    putFrame(http.base, base, turnId, kept.frame.jpeg)
                    kept.uploaded = true
                    return@launch
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    log.w(TAG, "frame retry failed: ${e.message}")
                }
            }
        }
    }

    // ---- OkHttp callbacks -> inbox

    private inner class Listener(private val g: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            post(Msg.WsOpen(g))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            post(Msg.WsText(g, text))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            post(Msg.WsClosed(g, code, reason, null))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            post(Msg.WsClosed(g, code, reason, null))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            post(Msg.WsClosed(g, -1, t.message, response?.code, response?.header("Retry-After")?.trim()?.toLongOrNull()))
            response?.close()
        }
    }

    private companion object {
        const val TAG = "AdapterClient"
        const val NORMAL_CLOSURE = 1000
        const val MAX_ASK_CHARS = 2_000
        val FRAME_RETRY_DELAYS_MS = listOf(500L, 1_500L, 3_000L)
    }
}
