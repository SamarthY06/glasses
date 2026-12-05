package dev.openvalet.glasses.glasses

import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.settings.FrameMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesStreamPolicyTest {
    @Test
    fun streamErrorsMapToActions() {
        assertEquals(StreamErrorAction.Restart, GlassesStreamPolicy.onStreamError("CRITICAL_STREAM_ERROR"))
        assertEquals(StreamErrorAction.Ignore, GlassesStreamPolicy.onStreamError("STREAM_ERROR"))
        assertEquals(StreamErrorAction.Ignore, GlassesStreamPolicy.onStreamError("TIMEOUT"))
        assertEquals(StreamErrorAction.PermissionDenied, GlassesStreamPolicy.onStreamError("PERMISSIONS_DENIED"))
        assertEquals(StreamErrorAction.Pause(GlassesStreamPolicy.REASON_HINGE), GlassesStreamPolicy.onStreamError("HINGE_CLOSED"))
        assertEquals(StreamErrorAction.Pause(GlassesStreamPolicy.REASON_THERMAL), GlassesStreamPolicy.onStreamError("THERMAL_HOT"))
        assertEquals(StreamErrorAction.Pause(GlassesStreamPolicy.REASON_BATTERY), GlassesStreamPolicy.onStreamError("BATTERY_LOW"))
        assertEquals(StreamErrorAction.Pause(GlassesStreamPolicy.REASON_POWER), GlassesStreamPolicy.onStreamError("PEAK_POWER_LIMIT"))
        assertEquals(StreamErrorAction.Ignore, GlassesStreamPolicy.onStreamError("SOMETHING_NEW"))
    }

    @Test
    fun streamStatesMap() {
        assertEquals(CameraStreamState.Streaming, GlassesStreamPolicy.onStreamState("STREAMING", CameraStreamState.Starting))
        assertEquals(CameraStreamState.Starting, GlassesStreamPolicy.onStreamState("STARTED", CameraStreamState.Off))
        // A pause reason from the error stream is kept until frames flow again.
        assertNull(GlassesStreamPolicy.onStreamState("PAUSED", CameraStreamState.Paused("x")))
        assertEquals(
            CameraStreamState.Paused(GlassesStreamPolicy.REASON_SESSION),
            GlassesStreamPolicy.onStreamState("PAUSED", CameraStreamState.Streaming),
        )
        assertEquals(CameraStreamState.Off, GlassesStreamPolicy.onStreamState("CLOSED", CameraStreamState.Streaming))
        assertTrue(GlassesStreamPolicy.isTerminalStreamState("STOPPED"))
        assertFalse(GlassesStreamPolicy.isTerminalStreamState("PAUSED"))
    }

    @Test
    fun cameraWantedByFrameMode() {
        assertTrue(GlassesStreamPolicy.wantsGlassesCamera(FrameMode.AUTO))
        assertTrue(GlassesStreamPolicy.wantsGlassesCamera(FrameMode.STREAM))
        assertTrue(GlassesStreamPolicy.wantsGlassesCamera(FrameMode.PHOTO))
        assertFalse(GlassesStreamPolicy.wantsGlassesCamera(FrameMode.PHONE))
        assertFalse(GlassesStreamPolicy.wantsGlassesCamera(FrameMode.OFF))
    }

    @Test
    fun linkStatusFromSessionAndCamera() {
        assertEquals(GlassesStatus.Connecting, GlassesStreamPolicy.linkStatus(SessionPhase.CONNECTING, CameraStreamState.Off))
        assertEquals(GlassesStatus.Ready(true), GlassesStreamPolicy.linkStatus(SessionPhase.STARTED, CameraStreamState.Streaming))
        assertEquals(GlassesStatus.Ready(false), GlassesStreamPolicy.linkStatus(SessionPhase.STARTED, CameraStreamState.Off))
        assertEquals(GlassesStatus.Ready(false), GlassesStreamPolicy.linkStatus(SessionPhase.STARTED, CameraStreamState.Failed("x")))
        assertEquals(GlassesStatus.Paused("hot"), GlassesStreamPolicy.linkStatus(SessionPhase.STARTED, CameraStreamState.Paused("hot")))
        assertEquals(
            GlassesStatus.Error(GlassesStreamPolicy.CAMERA_PERMISSION_MESSAGE),
            GlassesStreamPolicy.linkStatus(SessionPhase.STARTED, CameraStreamState.PermissionDenied),
        )
        assertEquals(
            GlassesStatus.Paused(GlassesStreamPolicy.REASON_SESSION),
            GlassesStreamPolicy.linkStatus(SessionPhase.PAUSED, CameraStreamState.Streaming),
        )
    }

    @Test
    fun retryDelaysBackOffAndCap() {
        assertEquals(1_000L, GlassesStreamPolicy.retryDelayMs(0))
        assertEquals(2_000L, GlassesStreamPolicy.retryDelayMs(1))
        assertEquals(30_000L, GlassesStreamPolicy.retryDelayMs(5))
        assertEquals(30_000L, GlassesStreamPolicy.retryDelayMs(50))
        assertEquals(1_000L, GlassesStreamPolicy.retryDelayMs(-1))
    }
}
