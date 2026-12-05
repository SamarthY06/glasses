package dev.openvalet.glasses.net

import dev.openvalet.glasses.core.BackendInfo
import dev.openvalet.glasses.core.BackendState
import dev.openvalet.glasses.core.SpeakSource
import dev.openvalet.glasses.core.TurnState

/** Wire strings -> core enums. Unknown values map to UNKNOWN (PROTOCOL §2.1, §11). */
fun BackendDto.toInfo(): BackendInfo = BackendInfo(state.toBackendState(), detail, api)

fun String.toBackendState(): BackendState = when (this) {
    "connecting" -> BackendState.CONNECTING
    "online" -> BackendState.ONLINE
    "offline" -> BackendState.OFFLINE
    "unauthorized" -> BackendState.UNAUTHORIZED
    "incompatible" -> BackendState.INCOMPATIBLE
    else -> BackendState.UNKNOWN
}

fun String.toTurnState(): TurnState = when (this) {
    "started" -> TurnState.STARTED
    "tool" -> TurnState.TOOL
    "waiting_desktop" -> TurnState.WAITING_DESKTOP
    "slow" -> TurnState.SLOW
    else -> TurnState.UNKNOWN
}

fun String.toSpeakSource(): SpeakSource = when (this) {
    "answer" -> SpeakSource.ANSWER
    "say" -> SpeakSource.SAY
    "narration" -> SpeakSource.NARRATION
    else -> SpeakSource.UNKNOWN
}
