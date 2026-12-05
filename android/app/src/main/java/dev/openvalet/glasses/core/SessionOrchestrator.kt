package dev.openvalet.glasses.core

import dev.openvalet.glasses.settings.GlassesSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * The session actor (PLAN §3.2). Adapters call [send] (non-suspending); one loop on the single-threaded
 * `core` dispatcher runs the pure [reduce] and hands effects to [TurnRunner], which launches them.
 */
class SessionOrchestrator(
    private val deps: SessionDeps,
    private val settings: StateFlow<GlassesSettings>,
    private val dispatchers: DispatcherProvider,
    private val clock: Clock,
    private val log: Logger,
    private val newTurnId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _timelines = MutableStateFlow<List<TimelineSnapshot>>(emptyList())
    /** Recent turn timelines, newest first (Diagnostics). */
    val timelines: StateFlow<List<TimelineSnapshot>> = _timelines.asStateFlow()

    private val lock = Any()
    @Volatile private var inbox: Channel<SessionEvent>? = null
    private var turnCfg = SessionConfig()

    /** Starts the actor loop in [scope] (the service scope). Idempotent while running. */
    fun start(scope: CoroutineScope) {
        val ch: Channel<SessionEvent>
        synchronized(lock) {
            if (inbox != null) return
            ch = Channel(Channel.UNLIMITED)
            inbox = ch
        }
        ch.trySend(SessionEvent.Start)
        scope.launch(dispatchers.core) {
            val post: (SessionEvent) -> Unit = { ch.trySend(it) }
            val runner = TurnRunner(deps, this, clock, log, post, _timelines)
            val collectors = launch {
                launch { deps.adapter.events.collect { post(SessionEvent.Adapter(it)) } }
                launch { deps.adapter.link.collect { post(SessionEvent.LinkChanged(it, clock.elapsedMs())) } }
                launch { deps.glasses.status.collect { post(SessionEvent.GlassesChanged(it)) } }
                for (source in deps.triggers) {
                    launch { source.triggers.collect { post(SessionEvent.Triggered(it, clock.elapsedMs())) } }
                }
            }
            try {
                for (e in ch) {
                    handle(e, runner)
                    if (e == SessionEvent.Stop) break
                }
            } finally {
                runner.shutdown()
                collectors.cancel()
            }
        }
    }

    /** Non-suspending; safe from any thread. Dropped when the session is not running. */
    fun send(e: SessionEvent) {
        inbox?.trySend(e)
    }

    /** Ends the open turn and stops the loop. Idempotent. */
    fun stop() {
        synchronized(lock) {
            val ch = inbox ?: return
            inbox = null
            ch.trySend(SessionEvent.Stop)
            ch.close()
        }
    }

    private fun handle(e: SessionEvent, runner: TurnRunner) {
        val s = _state.value
        val cfg = if (s.phase.turnId != null) turnCfg else SessionConfig.from(settings.value, s.link)
        val t = try {
            reduce(s, e, cfg, newTurnId)
        } catch (ex: Exception) {
            log.e(TAG, "reducer failed on ${e.javaClass.simpleName}", ex)
            return
        }
        _state.value = t.state
        if (t.effects.any { it is SessionEffect.BeginTurn }) turnCfg = cfg
        runner.observe(e)
        for (effect in t.effects) {
            try {
                runner.run(effect, turnCfg)
            } catch (ex: Exception) {
                log.e(TAG, "effect ${effect.javaClass.simpleName} failed", ex)
            }
        }
        runner.afterReduce(e)
    }

    private companion object {
        const val TAG = "Orchestrator"
    }
}
