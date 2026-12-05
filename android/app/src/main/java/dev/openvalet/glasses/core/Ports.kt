package dev.openvalet.glasses.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// ---------- Frames (WP3) ----------
enum class FrameSourceKind { GLASSES_STREAM, GLASSES_PHOTO, PHONE_CAMERA }

class EncodedFrame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    /** Clock.nowMs() at capture. */
    val capturedAtMs: Long,
    val source: FrameSourceKind,
)

interface FrameSource {
    val kind: FrameSourceKind
    /** Newest frame as JPEG (long edge <= settings.maxEdge), or null if none is available.
     *  Main-safe; never throws except CancellationException. */
    suspend fun capture(): EncodedFrame?
}

interface FrameSourceSelector {
    /** Non-blocking choice for a new turn; null = text-only turn. */
    fun select(): FrameSource?
}

// ---------- Speech to text (WP3, phone SpeechRecognizer) ----------
sealed interface SttResult {
    data class Partial(val text: String) : SttResult
    /** text may be empty (nothing heard). */
    data class Final(val text: String, val confidence: Float?) : SttResult
}

enum class SttErrorKind { NO_PERMISSION, UNAVAILABLE, BUSY, NETWORK, AUDIO, TIMEOUT, OTHER }

class SttException(val kind: SttErrorKind, message: String? = null, cause: Throwable? = null) :
    Exception(message, cause)

interface SpeechToText {
    /** True when a recognizer exists on this device and RECORD_AUDIO is granted. */
    val isAvailable: Boolean
    /** Cold flow. Collecting starts recognition; emits zero or more Partial, then exactly one Final,
     *  then completes. Recognition stops by itself after [maxMs] (the last Partial becomes Final).
     *  Fails with SttException. Cancelling the collector aborts recognition. */
    fun listen(languageTag: String, maxMs: Long): Flow<SttResult>
    /** Ask the active listen() to stop capturing and emit Final within ~1 s. Thread-safe; no-op if idle. */
    fun finish()
}

// ---------- Audio route (WP3) ----------
enum class InputRouteKind { GLASSES_SCO, PHONE_MIC }

interface RouteHandle : AutoCloseable {
    val kind: InputRouteKind
    /** Idempotent, non-blocking; restores the previous audio mode/device. */
    override fun close()
}

interface AudioRoute {
    /** Try Bluetooth SCO to the glasses for <= 1500 ms, else PHONE_MIC.
     *  Never throws except CancellationException. */
    suspend fun acquireInput(): RouteHandle
}

// ---------- Speech output (WP3, phone TextToSpeech) ----------
enum class Earcon { LISTEN, SENT, ERROR }

interface SpeechOutput {
    /** Speak one utterance on the current output (glasses when connected). Suspends until it has
     *  been spoken. Returns false if TTS is unavailable or failed. Cancellation stops it at once. */
    suspend fun speak(text: String): Boolean
    /** Fire-and-forget short tone on the current output. */
    fun earcon(kind: Earcon)
}

// ---------- Triggers (WP3: media buttons; WP2: screen + notification) ----------
enum class TriggerKind { PRESS, RELEASE, TOGGLE, INTERRUPT }
enum class TriggerOrigin { SCREEN, NOTIFICATION, MEDIA_BUTTON }
data class Trigger(val kind: TriggerKind, val origin: TriggerOrigin)

interface TriggerSource {
    /** Hot flow; emits only while the session runs. */
    val triggers: Flow<Trigger>
}

// ---------- Glasses link (WP3) ----------
sealed interface GlassesStatus {
    data object SdkUnavailable : GlassesStatus
    data object NotRegistered : GlassesStatus
    data object NoDevice : GlassesStatus
    data object Connecting : GlassesStatus
    data class Ready(val streaming: Boolean) : GlassesStatus
    data class Paused(val reason: String) : GlassesStatus
    data class Error(val message: String) : GlassesStatus
}

interface GlassesLink {
    val status: StateFlow<GlassesStatus>
    /** Starts the DAT session loop in [scope]; returns immediately; idempotent. */
    fun start(scope: CoroutineScope)
    /** Stops the session and releases the camera. Idempotent. */
    fun stop()
}

// ---------- Adapter link (WP2 net/ implements; core consumes) ----------
enum class DisconnectReason { NETWORK, AUTH, PROTOCOL, SUPERSEDED, SHUTDOWN, LOCKED_OUT }

enum class BackendState { CONNECTING, ONLINE, OFFLINE, UNAUTHORIZED, INCOMPATIBLE, UNKNOWN }

/** The adapter's link to OpenValet (PROTOCOL §4.9). */
data class BackendInfo(val state: BackendState, val detail: String?, val api: String?)

sealed interface LinkStatus {
    data object Unpaired : LinkStatus
    data object Connecting : LinkStatus
    data class Connected(
        val adapterVersion: String,
        val backend: BackendInfo,
        val turnTimeoutMs: Long,
        val confirmWindowMs: Long,
    ) : LinkStatus
    data class Disconnected(val reason: DisconnectReason, val retryInMs: Long?) : LinkStatus
}

data class AskRequest(
    val turnId: String,
    val text: String,
    val hasFrame: Boolean,
    val frameCapturedAtMs: Long?,
    val languageTag: String,
    val sttConfidence: Float?,
)

enum class TurnState { STARTED, TOOL, WAITING_DESKTOP, SLOW, UNKNOWN }
enum class SpeakSource { ANSWER, SAY, NARRATION, UNKNOWN }

sealed interface AdapterEvent {
    val turnId: String?
    data class Acked(override val turnId: String, val duplicate: Boolean) : AdapterEvent
    data class Status(override val turnId: String, val state: TurnState, val tool: String?, val text: String?) : AdapterEvent
    data class Speak(override val turnId: String, val index: Int, val text: String, val source: SpeakSource) : AdapterEvent
    /** receivedAtMs = Clock.elapsedMs() when the phone decoded it (expiresInMs counts from then). */
    data class Confirm(
        override val turnId: String, val questionId: String, val prompt: String,
        val summary: String, val target: String, val expiresInMs: Long, val receivedAtMs: Long,
    ) : AdapterEvent
    /** outcome is passed through as a string (approved, denied, changed, answered, expired, skipped, cancelled, ...). */
    data class ConfirmClosed(override val turnId: String, val questionId: String, val outcome: String) : AdapterEvent
    /** Terminal. */
    data class Reply(override val turnId: String, val text: String, val chunks: Int, val interrupted: Boolean) : AdapterEvent
    /** Terminal when turnId != null. */
    data class Failed(
        override val turnId: String?, val code: String, val message: String,
        val retryable: Boolean, val agentKind: String?,
    ) : AdapterEvent
    data class Backend(val info: BackendInfo) : AdapterEvent { override val turnId: String? get() = null }
}

class AdapterUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface AdapterGateway {
    val link: StateFlow<LinkStatus>
    /** Hot (replay 0, extraBufferCapacity 256). Terminal events are emitted once per turnId (duplicates
     *  filtered) and re-emitted on start() until consumed(). */
    val events: SharedFlow<AdapterEvent>
    /** Launch the connection supervisor in [scope] (the service scope). Idempotent. */
    fun start(scope: CoroutineScope)
    /** Close the socket with 1000 and stop the supervisor. Idempotent. */
    fun stop()
    /** Mark a terminal event as handled so it is not re-emitted. */
    fun consumed(turnId: String)
    /** Skip the backoff wait and connect now. Non-blocking. */
    fun connectNow()
    /** PUT /v1/frames/{turnId}. Keeps frame.jpeg until the turn's terminal message or cancel and re-PUTs
     *  the identical bytes after a reconnect/reset or a failed attempt.
     *  Throws AdapterUnavailableException or IOException (first attempt only). Cancellable. */
    suspend fun uploadFrame(turnId: String, frame: EncodedFrame)
    /** Queues the ask on the socket (waits <= 5 s for a link); resends are handled internally.
     *  Throws AdapterUnavailableException. */
    suspend fun ask(request: AskRequest)
    /** Fire-and-forget cancel. */
    fun cancel(turnId: String)
    /** Fire-and-forget answer to an open confirm. At least one of text/approved is non-null. */
    fun answer(turnId: String, questionId: String, text: String?, approved: Boolean?)
    /** Fire-and-forget reset (fresh OpenValet voice session). */
    fun reset(hard: Boolean)
}

// ---------- Orchestrator wiring (WP2) ----------
data class SessionDeps(
    val frames: FrameSourceSelector,
    val stt: SpeechToText,
    val route: AudioRoute,
    val speech: SpeechOutput,
    val adapter: AdapterGateway,
    val glasses: GlassesLink,
    val triggers: List<TriggerSource>,
)
