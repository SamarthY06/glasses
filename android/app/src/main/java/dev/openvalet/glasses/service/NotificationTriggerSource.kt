package dev.openvalet.glasses.service

import dev.openvalet.glasses.core.Trigger
import dev.openvalet.glasses.core.TriggerKind
import dev.openvalet.glasses.core.TriggerOrigin
import dev.openvalet.glasses.core.TriggerSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Talk / Stop talking actions on the session notification. */
class NotificationTriggerSource : TriggerSource {
    private val flow = MutableSharedFlow<Trigger>(extraBufferCapacity = 8)
    override val triggers: Flow<Trigger> = flow.asSharedFlow()

    fun emit(kind: TriggerKind) {
        flow.tryEmit(Trigger(kind, TriggerOrigin.NOTIFICATION))
    }
}
