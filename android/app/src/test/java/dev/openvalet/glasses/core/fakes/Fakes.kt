package dev.openvalet.glasses.core.fakes

import dev.openvalet.glasses.core.AdapterEvent
import dev.openvalet.glasses.core.AdapterGateway
import dev.openvalet.glasses.core.AdapterUnavailableException
import dev.openvalet.glasses.core.AskRequest
import dev.openvalet.glasses.core.AudioRoute
import dev.openvalet.glasses.core.BackendInfo
import dev.openvalet.glasses.core.BackendState
import dev.openvalet.glasses.core.Clock
import dev.openvalet.glasses.core.DispatcherProvider
import dev.openvalet.glasses.core.Earcon
import dev.openvalet.glasses.core.EncodedFrame
import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceKind
import dev.openvalet.glasses.core.FrameSourceSelector
import dev.openvalet.glasses.core.GlassesLink
import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.core.InputRouteKind
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.core.Logger
import dev.openvalet.glasses.core.RouteHandle
import dev.openvalet.glasses.core.SpeechOutput
import dev.openvalet.glasses.core.SpeechToText
import dev.openvalet.glasses.core.SttErrorKind
import dev.openvalet.glasses.core.SttException
import dev.openvalet.glasses.core.SttResult
import dev.openvalet.glasses.core.Trigger
import dev.openvalet.glasses.core.TriggerKind
import dev.openvalet.glasses.core.TriggerOrigin
import dev.openvalet.glasses.core.TriggerSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestCoroutineScheduler

class TestDispatchers(d: CoroutineDispatcher) : DispatcherProvider {
    override val main = d
    override val core = d
    override val default = d
    override val io = d
}

class TestClock(private val scheduler: TestCoroutineScheduler) : Clock {
    override fun nowMs() = 1_764_950_400_000L + scheduler.currentTime
    override fun elapsedMs() = scheduler.currentTime
}

object SilentLogger : Logger {
    override fun d(tag: String, msg: String) = Unit
    override fun i(tag: String, msg: String) = Unit
    override fun w(tag: String, msg: String, t: Throwable?) = Unit
    override fun e(tag: String, msg: String, t: Throwable?) {
        System.err.println("E/$tag: $msg ${t ?: ""}")
    }
}

class FakeFrameSource(
    private val clock: Clock,
    var captureDelayMs: Long = 50,
    var result: Boolean = true,
    override val kind: FrameSourceKind = FrameSourceKind.GLASSES_STREAM,
) : FrameSource {
    var captures = 0
    override suspend fun capture(): EncodedFrame? {
        captures++
        delay(captureDelayMs)
        return if (result) EncodedFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1), 4, 3, clock.nowMs(), kind) else null
    }
}

class FakeSelector(var source: FrameSource?) : FrameSourceSelector {
    override fun select(): FrameSource? = source
}

/** Recognition is driven by the test: [partial], [final], [fail]. */
class FakeStt : SpeechToText {
    override val isAvailable = true
    val listens = mutableListOf<Pair<String, Long>>()
    var finishes = 0
    private var current: Channel<SttResult>? = null
    val active: Boolean get() = current != null

    override fun listen(languageTag: String, maxMs: Long): Flow<SttResult> = flow {
        val ch = Channel<SttResult>(Channel.UNLIMITED)
        current = ch
        listens += languageTag to maxMs
        try {
            for (r in ch) {
                emit(r)
                if (r is SttResult.Final) break
            }
        } finally {
            if (current === ch) current = null
        }
    }

    override fun finish() {
        finishes++
    }

    fun partial(text: String) = check(current!!.trySend(SttResult.Partial(text)).isSuccess)
    fun final(text: String, confidence: Float? = 0.9f) = check(current!!.trySend(SttResult.Final(text, confidence)).isSuccess)
    fun fail(kind: SttErrorKind) = current!!.close(SttException(kind))
}

class FakeRoute : AudioRoute {
    var acquired = 0
    var closed = 0
    override suspend fun acquireInput(): RouteHandle {
        acquired++
        return object : RouteHandle {
            private var done = false
            override val kind = InputRouteKind.PHONE_MIC
            override fun close() {
                if (!done) {
                    done = true
                    closed++
                }
            }
        }
    }
}

class FakeSpeech(private val clock: Clock, var msPerUtterance: Long = 1_000) : SpeechOutput {
    /** Utterances that were spoken to the end. */
    val spoken = mutableListOf<String>()
    /** Utterances that were started (including cut ones). */
    val started = mutableListOf<Pair<Long, String>>()
    val cut = mutableListOf<String>()
    val earcons = mutableListOf<Earcon>()

    override suspend fun speak(text: String): Boolean {
        started += clock.elapsedMs() to text
        try {
            delay(msPerUtterance)
        } catch (c: CancellationException) {
            cut += text
            throw c
        }
        spoken += text
        return true
    }

    override fun earcon(kind: Earcon) {
        earcons += kind
    }
}

class FakeAdapter(private val clock: Clock) : AdapterGateway {
    val connected = LinkStatus.Connected("0.1.0", BackendInfo(BackendState.ONLINE, null, "1.3"), 300_000, 10_000)
    override val link = MutableStateFlow<LinkStatus>(connected)
    private val flow = MutableSharedFlow<AdapterEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<AdapterEvent> = flow

    var uploadDelayMs = 100L
    var askError: Exception? = null
    val asks = mutableListOf<Pair<Long, AskRequest>>()
    val uploads = mutableListOf<Pair<Long, String>>()
    val uploadsCancelled = mutableListOf<String>()
    val cancels = mutableListOf<String>()
    val answers = mutableListOf<Triple<String, String?, Boolean?>>()
    val resets = mutableListOf<Boolean>()
    val consumed = mutableListOf<String>()
    var connectNows = 0

    fun emit(e: AdapterEvent) = check(flow.tryEmit(e))

    override fun start(scope: CoroutineScope) = Unit
    override fun stop() = Unit
    override fun consumed(turnId: String) {
        consumed += turnId
    }
    override fun connectNow() {
        connectNows++
    }

    override suspend fun uploadFrame(turnId: String, frame: EncodedFrame) {
        try {
            delay(uploadDelayMs)
        } catch (c: CancellationException) {
            uploadsCancelled += turnId
            throw c
        }
        uploads += clock.elapsedMs() to turnId
    }

    override suspend fun ask(request: AskRequest) {
        askError?.let { throw it }
        asks += clock.elapsedMs() to request
    }

    override fun cancel(turnId: String) {
        cancels += turnId
    }

    override fun answer(turnId: String, questionId: String, text: String?, approved: Boolean?) {
        answers += Triple(questionId, text, approved)
    }

    override fun reset(hard: Boolean) {
        resets += hard
    }

    fun unavailable() {
        askError = AdapterUnavailableException("down")
    }
}

class FakeGlasses : GlassesLink {
    override val status: StateFlow<GlassesStatus> = MutableStateFlow(GlassesStatus.Ready(streaming = true))
    override fun start(scope: CoroutineScope) = Unit
    override fun stop() = Unit
}

class FakeTriggers : TriggerSource {
    private val flow = MutableSharedFlow<Trigger>(extraBufferCapacity = 16)
    override val triggers: Flow<Trigger> = flow
    fun fire(kind: TriggerKind) = check(flow.tryEmit(Trigger(kind, TriggerOrigin.SCREEN)))
}
