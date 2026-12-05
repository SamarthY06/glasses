package dev.openvalet.glasses.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairIntentRouterTest {
    private val uri = "glasses://pair?v=1&hosts=192.168.1.20&port=7717&token=Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o&name=mac"
    private val default = setOf("android.intent.category.DEFAULT")

    @Test fun `explicit PAIR intent with a valid uri asks for confirmation`() {
        val r = PairIntentRouter.route(PairIntentRouter.ACTION_PAIR, null, default, uri)
        assertTrue(r is PairRoute.Confirm)
        assertEquals("mac", (r as PairRoute.Confirm).info.name)
    }

    @Test fun `browsable or data-carrying PAIR intents are rejected`() {
        assertEquals(
            PairRoute.Reject,
            PairIntentRouter.route(PairIntentRouter.ACTION_PAIR, null, default + "android.intent.category.BROWSABLE", uri),
        )
        assertEquals(PairRoute.Reject, PairIntentRouter.route(PairIntentRouter.ACTION_PAIR, "glasses", default, uri))
    }

    @Test fun `PAIR without a valid uri is rejected`() {
        assertEquals(PairRoute.Reject, PairIntentRouter.route(PairIntentRouter.ACTION_PAIR, null, default, null))
        assertEquals(PairRoute.Reject, PairIntentRouter.route(PairIntentRouter.ACTION_PAIR, null, default, "glasses://pair?v=1"))
    }

    @Test fun `glasses VIEW intents are not pairing (they are the DAT callback)`() {
        assertEquals(
            PairRoute.NotPairing,
            PairIntentRouter.route("android.intent.action.VIEW", "glasses", setOf("android.intent.category.BROWSABLE"), uri),
        )
    }

    @Test fun `launcher and empty intents are not pairing`() {
        assertEquals(PairRoute.NotPairing, PairIntentRouter.route("android.intent.action.MAIN", null, emptySet(), null))
        assertEquals(PairRoute.NotPairing, PairIntentRouter.route(null, null, emptySet(), uri))
    }
}
