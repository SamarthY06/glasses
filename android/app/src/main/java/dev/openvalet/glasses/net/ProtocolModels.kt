package dev.openvalet.glasses.net

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Kotlin mirrors of `protocol/schemas/` (PROTOCOL §3, §4, §5, §10). Field names follow the wire
 * (snake_case via @SerialName). Enum-like fields are Strings so new values never break decoding.
 */
const val PROTOCOL_VERSION = 1

val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    classDiscriminator = "type"
}

// ---------------------------------------------------------------- phone -> adapter

@Serializable
sealed interface ClientMessage

@Serializable
data class ResumeInfo(
    @SerialName("session_id") val sessionId: String,
    @SerialName("last_seq") val lastSeq: Long,
)

@Serializable
@SerialName("hello")
data class HelloMsg(
    val protocol: Int = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("app_version") val appVersion: String,
    val resume: ResumeInfo? = null,
) : ClientMessage

@Serializable
@SerialName("ask")
data class AskMsg(
    @SerialName("turn_id") val turnId: String,
    val text: String,
    @SerialName("has_frame") val hasFrame: Boolean,
    @SerialName("frame_captured_at") val frameCapturedAt: Long? = null,
    val lang: String? = null,
    @SerialName("stt_confidence") val sttConfidence: Double? = null,
) : ClientMessage

@Serializable
@SerialName("cancel")
data class CancelMsg(@SerialName("turn_id") val turnId: String) : ClientMessage

@Serializable
@SerialName("answer")
data class AnswerMsg(
    @SerialName("turn_id") val turnId: String,
    @SerialName("question_id") val questionId: String,
    val text: String? = null,
    val approved: Boolean? = null,
) : ClientMessage

@Serializable
@SerialName("reset")
data class ResetMsg(val hard: Boolean? = null) : ClientMessage

@Serializable
@SerialName("ping")
data class PingMsg(val nonce: Long) : ClientMessage

// ---------------------------------------------------------------- adapter -> phone

@Serializable
sealed interface ServerMessage {
    val seq: Long
}

@Serializable
data class BackendDto(
    val state: String,
    val detail: String? = null,
    val api: String? = null,
)

@Serializable
data class LimitsDto(
    @SerialName("max_ws_message_bytes") val maxWsMessageBytes: Long,
    @SerialName("max_frame_bytes") val maxFrameBytes: Long,
    @SerialName("max_ask_text_chars") val maxAskTextChars: Int,
    @SerialName("soft_timeout_ms") val softTimeoutMs: Long,
    @SerialName("turn_timeout_ms") val turnTimeoutMs: Long,
    @SerialName("confirm_window_ms") val confirmWindowMs: Long,
)

@Serializable
@SerialName("welcome")
data class WelcomeMsg(
    override val seq: Long = 0,
    val protocol: Int,
    @SerialName("session_id") val sessionId: String,
    @SerialName("adapter_version") val adapterVersion: String,
    val resume: String,
    val replayed: Int,
    val backend: BackendDto,
    val limits: LimitsDto,
) : ServerMessage

@Serializable
@SerialName("ack")
data class AckMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    val duplicate: Boolean,
) : ServerMessage

@Serializable
@SerialName("status")
data class StatusMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    val state: String,
    val tool: String? = null,
    val text: String? = null,
) : ServerMessage

@Serializable
@SerialName("speak")
data class SpeakMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    val index: Int,
    val text: String,
    val source: String,
) : ServerMessage

@Serializable
@SerialName("confirm")
data class ConfirmMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    @SerialName("question_id") val questionId: String,
    val prompt: String,
    val summary: String,
    val target: String,
    @SerialName("expires_in_ms") val expiresInMs: Long,
) : ServerMessage

@Serializable
@SerialName("confirm_closed")
data class ConfirmClosedMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    @SerialName("question_id") val questionId: String,
    val outcome: String,
) : ServerMessage

@Serializable
@SerialName("reply")
data class ReplyMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String,
    val text: String,
    val chunks: Int,
    val interrupted: Boolean,
    @SerialName("duration_ms") val durationMs: Long? = null,
) : ServerMessage

@Serializable
@SerialName("error")
data class ErrorMsg(
    override val seq: Long,
    @SerialName("turn_id") val turnId: String? = null,
    val code: String,
    val message: String,
    val retryable: Boolean,
    @SerialName("agent_kind") val agentKind: String? = null,
) : ServerMessage

@Serializable
@SerialName("pong")
data class PongMsg(override val seq: Long = 0, val nonce: Long) : ServerMessage

@Serializable
@SerialName("backend_state")
data class BackendStateMsg(override val seq: Long, val backend: BackendDto) : ServerMessage

// ---------------------------------------------------------------- HTTP + pairing

@Serializable
data class HealthInfo(
    val ok: Boolean,
    val name: String,
    @SerialName("adapter_version") val adapterVersion: String,
    val protocol: Int,
)

@Serializable
data class FramePutResponse(@SerialName("turn_id") val turnId: String, val bytes: Long)

@Serializable
data class HttpErrorBody(val error: String, val message: String)

/** The pairing payload (`pairing.schema.json`), carried in the `glasses://pair?...` URI. */
@Serializable
data class PairingInfo(
    val v: Int = 1,
    val hosts: List<String>,
    val port: Int,
    val token: String,
    val name: String? = null,
)

// ---------------------------------------------------------------- codec

private val serverSerializers: Map<String, KSerializer<out ServerMessage>> = mapOf(
    "welcome" to WelcomeMsg.serializer(),
    "ack" to AckMsg.serializer(),
    "status" to StatusMsg.serializer(),
    "speak" to SpeakMsg.serializer(),
    "confirm" to ConfirmMsg.serializer(),
    "confirm_closed" to ConfirmClosedMsg.serializer(),
    "reply" to ReplyMsg.serializer(),
    "error" to ErrorMsg.serializer(),
    "pong" to PongMsg.serializer(),
    "backend_state" to BackendStateMsg.serializer(),
)

/** Decodes one adapter message. Returns null for an unknown `type` or a malformed message (logged by caller). */
fun decodeServer(text: String): ServerMessage? {
    val obj = try {
        ProtocolJson.parseToJsonElement(text) as? JsonObject
    } catch (e: SerializationException) {
        null
    } ?: return null
    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
    val serializer = serverSerializers[type] ?: return null
    val body = JsonObject(obj - "type")
    return try {
        ProtocolJson.decodeFromJsonElement(serializer, body)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}

fun encodeClient(msg: ClientMessage): String = ProtocolJson.encodeToString(ClientMessage.serializer(), msg)

/** Used by tests (fake adapter) and Diagnostics. */
fun encodeServer(msg: ServerMessage): String = ProtocolJson.encodeToString(ServerMessage.serializer(), msg)

/** True when `type` is a known adapter message type. */
fun isKnownServerType(type: String): Boolean = type in serverSerializers
