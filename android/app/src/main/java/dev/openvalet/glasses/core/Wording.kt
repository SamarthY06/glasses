package dev.openvalet.glasses.core

/** Everything Glasses itself says (PROTOCOL §6.1). OpenValet's answers are spoken as they come. */
object Wording {
    const val CANT_REACH_MAC = "I can't reach your Mac."
    const val STILL_WORKING = "Still working on it."
    const val NO_ANSWER = "Sorry, no answer from your Mac."
    const val LOST_CONNECTION = "I lost the connection to your Mac."
    const val WONT_DO_IT = "Okay, I won't."
    const val CONFIRM_EXPIRED = "I didn't hear a yes, so I didn't do it."
    const val STARTING_FRESH = "Okay, starting a fresh conversation."

    /** Phrase for a turn-ending error, or null when an earcon is enough. */
    fun forError(code: String, agentKind: String?): String? = when (code) {
        "E_BACKEND_OFFLINE" -> "OpenValet isn't running on your Mac."
        "E_BACKEND_AUTH" -> "Glasses can't sign in to OpenValet. Restart OpenValet."
        "E_BACKEND_INCOMPATIBLE" -> "OpenValet was updated. Update the Glasses adapter."
        "E_BACKEND_BUSY" -> "Your Mac is busy with another voice request."
        "E_PAUSED" -> "OpenValet is paused."
        "E_INTERRUPTED" -> "OpenValet restarted. Please ask again."
        "E_TIMEOUT" -> NO_ANSWER
        "E_AGENT" -> when (agentKind) {
            "auth" -> "Claude isn't signed in on your Mac."
            "rate_limit" -> "Claude is rate limited right now."
            "network" -> "Your Mac can't reach Claude."
            "cli_missing" -> "Claude isn't installed on your Mac."
            "timeout" -> "Claude took too long."
            "paused" -> "OpenValet is paused."
            else -> "Something went wrong on your Mac."
        }
        else -> null
    }
}
