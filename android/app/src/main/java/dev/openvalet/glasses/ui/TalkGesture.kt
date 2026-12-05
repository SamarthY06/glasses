package dev.openvalet.glasses.ui

import dev.openvalet.glasses.core.Phase
import dev.openvalet.glasses.core.TriggerKind

/**
 * Pure mapping of the Talk button gesture to triggers: hold = push-to-talk, tap = toggle,
 * tap while answering = interrupt, tap while confirming = listen again.
 */
object TalkGesture {
    const val HOLD_MS = 400L

    /** Trigger to emit when the finger goes down, given the phase at that moment. */
    fun onDown(phase: Phase): TriggerKind? = when (phase) {
        Phase.Idle, Phase.Ready -> TriggerKind.PRESS
        else -> null
    }

    /** Trigger to emit when the finger lifts after [heldMs], given the phase when it went down. */
    fun onUp(phaseAtDown: Phase, heldMs: Long): TriggerKind? = when (phaseAtDown) {
        Phase.Idle, Phase.Ready -> if (heldMs >= HOLD_MS) TriggerKind.RELEASE else null
        is Phase.Listening -> TriggerKind.TOGGLE
        is Phase.Answering -> TriggerKind.INTERRUPT
        is Phase.Confirming -> TriggerKind.PRESS
        Phase.Off -> null
    }
}
