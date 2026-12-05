package dev.openvalet.glasses.ui

import dev.openvalet.glasses.core.BackendState
import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.ui.components.ChipTone

/** Pure labels for the status chips. */
object StatusText {
    fun link(l: LinkStatus): Pair<String, ChipTone> = when (l) {
        LinkStatus.Unpaired -> "not paired" to ChipTone.OFF
        LinkStatus.Connecting -> "connecting" to ChipTone.WAIT
        is LinkStatus.Connected -> "connected" to ChipTone.GOOD
        is LinkStatus.Disconnected -> {
            val retry = l.retryInMs?.let { " (retry in ${(it + 999) / 1000} s)" } ?: ""
            "${l.reason.name.lowercase().replace('_', ' ')}$retry" to ChipTone.BAD
        }
    }

    fun backend(l: LinkStatus): Pair<String, ChipTone> {
        val b = (l as? LinkStatus.Connected)?.backend ?: return "unknown" to ChipTone.OFF
        val tone = when (b.state) {
            BackendState.ONLINE -> ChipTone.GOOD
            BackendState.CONNECTING -> ChipTone.WAIT
            BackendState.UNKNOWN -> ChipTone.OFF
            else -> ChipTone.BAD
        }
        return b.state.name.lowercase() to tone
    }

    fun glasses(g: GlassesStatus): Pair<String, ChipTone> = when (g) {
        GlassesStatus.SdkUnavailable -> "SDK unavailable" to ChipTone.BAD
        GlassesStatus.NotRegistered -> "not registered" to ChipTone.OFF
        GlassesStatus.NoDevice -> "no glasses" to ChipTone.OFF
        GlassesStatus.Connecting -> "connecting" to ChipTone.WAIT
        is GlassesStatus.Ready -> (if (g.streaming) "streaming" else "ready") to ChipTone.GOOD
        is GlassesStatus.Paused -> "paused: ${g.reason}" to ChipTone.WAIT
        is GlassesStatus.Error -> g.message to ChipTone.BAD
    }
}
