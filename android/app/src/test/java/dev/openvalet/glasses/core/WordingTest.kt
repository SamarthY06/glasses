package dev.openvalet.glasses.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WordingTest {
    @Test fun `backend errors have phrases`() {
        assertEquals("OpenValet isn't running on your Mac.", Wording.forError("E_BACKEND_OFFLINE", null))
        assertEquals("Glasses can't sign in to OpenValet. Restart OpenValet.", Wording.forError("E_BACKEND_AUTH", null))
        assertEquals("OpenValet was updated. Update the Glasses adapter.", Wording.forError("E_BACKEND_INCOMPATIBLE", null))
        assertEquals("Your Mac is busy with another voice request.", Wording.forError("E_BACKEND_BUSY", null))
        assertEquals("OpenValet is paused.", Wording.forError("E_PAUSED", null))
        assertEquals("OpenValet restarted. Please ask again.", Wording.forError("E_INTERRUPTED", null))
        assertEquals(Wording.NO_ANSWER, Wording.forError("E_TIMEOUT", null))
    }

    @Test fun `agent kinds map to phrases`() {
        mapOf(
            "auth" to "Claude isn't signed in on your Mac.",
            "rate_limit" to "Claude is rate limited right now.",
            "network" to "Your Mac can't reach Claude.",
            "cli_missing" to "Claude isn't installed on your Mac.",
            "timeout" to "Claude took too long.",
            "internal" to "Something went wrong on your Mac.",
            "brand_new_kind" to "Something went wrong on your Mac.",
        ).forEach { (kind, phrase) -> assertEquals(phrase, Wording.forError("E_AGENT", kind)) }
        assertEquals("Something went wrong on your Mac.", Wording.forError("E_AGENT", null))
    }

    @Test fun `earcon-only codes return null`() {
        listOf("E_BAD_REQUEST", "E_TOO_LARGE", "E_RATE_LIMITED", "E_CANCELLED", "E_INTERNAL", "E_FUTURE").forEach {
            assertNull(it, Wording.forError(it, null))
        }
    }
}
