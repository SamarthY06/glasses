package dev.openvalet.glasses.settings

import dev.openvalet.glasses.net.PairingInfo

sealed interface PairRoute {
    /** A valid pairing request: show the confirmation screen (Mac name + hosts) before saving. */
    data class Confirm(val info: PairingInfo) : PairRoute
    /** A pairing attempt that must be ignored (browsable, or malformed). */
    data object Reject : PairRoute
    /** Not a pairing intent (launcher, DAT callback, ...). */
    data object NotPairing : PairRoute
}

/**
 * Pairing arrives only through the explicit, non-browsable `dev.openvalet.glasses.PAIR` action with a
 * `pair_uri` extra (PROTOCOL §10). `glasses://` VIEW intents belong to the Meta DAT callback. Pure.
 */
object PairIntentRouter {
    const val ACTION_PAIR = "dev.openvalet.glasses.PAIR"
    const val EXTRA_PAIR_URI = "pair_uri"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val CATEGORY_BROWSABLE = "android.intent.category.BROWSABLE"

    fun route(action: String?, scheme: String?, categories: Set<String>, pairExtra: String?): PairRoute = when {
        action == ACTION_PAIR -> {
            if (CATEGORY_BROWSABLE in categories || scheme != null) {
                PairRoute.Reject
            } else {
                pairExtra?.let(PairingUri::parse)?.let { PairRoute.Confirm(it) } ?: PairRoute.Reject
            }
        }
        action == ACTION_VIEW && scheme.equals("glasses", ignoreCase = true) -> PairRoute.NotPairing
        else -> PairRoute.NotPairing
    }
}
