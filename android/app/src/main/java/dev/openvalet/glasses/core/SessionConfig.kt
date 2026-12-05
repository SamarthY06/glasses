package dev.openvalet.glasses.core

import dev.openvalet.glasses.settings.GlassesSettings

/** Per-turn configuration, built from settings at BeginTurn (settings changes apply to the next turn). */
data class SessionConfig(
    val sttMaxMs: Long = 30_000,
    val replyTimeoutMs: Long = 305_000,
    val confirmMarginMs: Long = 1_500,
    val language: String = "en-US",
    val speakNarration: Boolean = true,
) {
    companion object {
        private const val REPLY_GRACE_MS = 5_000L

        fun from(s: GlassesSettings, link: LinkStatus): SessionConfig {
            val defaults = SessionConfig()
            val reply = (link as? LinkStatus.Connected)?.turnTimeoutMs?.takeIf { it > 0 }?.plus(REPLY_GRACE_MS)
            return defaults.copy(
                replyTimeoutMs = reply ?: defaults.replyTimeoutMs,
                language = s.language.ifBlank { defaults.language },
                speakNarration = s.speakNarration,
            )
        }
    }
}
