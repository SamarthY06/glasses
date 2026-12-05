package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.FrameSource
import dev.openvalet.glasses.core.FrameSourceSelector
import dev.openvalet.glasses.settings.FrameMode
import dev.openvalet.glasses.settings.GlassesSettings

/** Cheap, non-blocking facts the selector needs (implemented by GlassesModule from live state). */
interface FrameAvailability {
    /** A stream frame newer than [GlassesStreamFrameSource.MAX_AGE_MS] is buffered. */
    fun hasFreshStreamFrame(): Boolean
    /** The glasses camera stream is in STREAMING (photo capture only works then). */
    fun isStreaming(): Boolean
    /** The phone has a camera and the CAMERA runtime permission is granted. */
    fun phoneCameraUsable(): Boolean
}

/**
 * Picks the frame source for a new turn from the frame mode in Settings (read per call, so a
 * settings change applies to the next turn). AUTO: fresh stream frame → glasses photo only while
 * the stream is STREAMING → phone camera (if the fallback is on) → text-only.
 * Forced modes never fall back to another source.
 */
class DefaultFrameSourceSelector(
    private val settings: () -> GlassesSettings,
    private val stream: FrameSource,
    private val photo: FrameSource,
    private val phone: FrameSource,
    private val availability: FrameAvailability,
) : FrameSourceSelector {

    override fun select(): FrameSource? {
        val s = settings()
        return when (s.frameMode) {
            FrameMode.OFF -> null
            FrameMode.PHONE -> phone.takeIf { availability.phoneCameraUsable() }
            FrameMode.STREAM -> stream.takeIf { availability.hasFreshStreamFrame() || availability.isStreaming() }
            FrameMode.PHOTO -> photo.takeIf { availability.isStreaming() }
            FrameMode.AUTO -> when {
                availability.hasFreshStreamFrame() -> stream
                availability.isStreaming() -> photo
                s.phoneCameraFallback && availability.phoneCameraUsable() -> phone
                else -> null
            }
        }
    }
}
