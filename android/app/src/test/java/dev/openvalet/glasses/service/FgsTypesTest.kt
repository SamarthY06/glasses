package dev.openvalet.glasses.service

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FgsTypesTest {
    private val all = setOf(FgsTypes.RECORD_AUDIO, FgsTypes.CAMERA, FgsTypes.BLUETOOTH_CONNECT, FgsTypes.CHANGE_NETWORK_STATE)

    @Test fun `everything granted with phone camera`() {
        assertEquals(
            FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or FOREGROUND_SERVICE_TYPE_MICROPHONE or FOREGROUND_SERVICE_TYPE_CAMERA,
            FgsTypes.fgsTypesFor(all, phoneCamera = true, sdkInt = 34),
        )
    }

    @Test fun `camera type only when the phone camera is used`() {
        assertEquals(
            FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or FOREGROUND_SERVICE_TYPE_MICROPHONE,
            FgsTypes.fgsTypesFor(all, phoneCamera = false, sdkInt = 34),
        )
        assertEquals(
            FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or FOREGROUND_SERVICE_TYPE_MICROPHONE,
            FgsTypes.fgsTypesFor(all - FgsTypes.CAMERA, phoneCamera = true, sdkInt = 34),
        )
    }

    @Test fun `no microphone type without RECORD_AUDIO`() {
        assertEquals(FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, FgsTypes.fgsTypesFor(setOf(FgsTypes.CHANGE_NETWORK_STATE), false))
        assertEquals(0, FgsTypes.fgsTypesFor(emptySet(), false))
    }

    @Test fun `API 29 asks only for connectedDevice`() {
        assertEquals(FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, FgsTypes.fgsTypesFor(all, phoneCamera = true, sdkInt = 29))
    }

    @Test fun `start needs the microphone`() {
        assertTrue(FgsTypes.canStart(setOf(FgsTypes.RECORD_AUDIO)))
        assertFalse(FgsTypes.canStart(all - FgsTypes.RECORD_AUDIO))
    }

    @Test fun `phone camera use follows fallback and frame mode`() {
        assertTrue(FgsTypes.usesPhoneCamera(true, dev.openvalet.glasses.settings.FrameMode.AUTO))
        assertTrue(FgsTypes.usesPhoneCamera(true, dev.openvalet.glasses.settings.FrameMode.PHONE))
        assertFalse(FgsTypes.usesPhoneCamera(false, dev.openvalet.glasses.settings.FrameMode.PHONE))
        dev.openvalet.glasses.settings.FrameMode.entries
            .filter { it != dev.openvalet.glasses.settings.FrameMode.AUTO && it != dev.openvalet.glasses.settings.FrameMode.PHONE }
            .forEach { assertFalse(FgsTypes.usesPhoneCamera(true, it)) }
    }

    @Test fun `failed start uses the always-allowed connected device type`() {
        assertEquals(FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, FgsTypes.FAILED_START_TYPE)
    }
}
