package dev.openvalet.glasses.service

import android.content.pm.ServiceInfo
import android.os.Build
import dev.openvalet.glasses.settings.FrameMode

/**
 * Which foreground-service types may be requested with the permissions granted right now (Android 14
 * throws if a type's prerequisite permission is missing). Pure; the constants are compile-time ints.
 */
@android.annotation.SuppressLint("InlinedApi")
object FgsTypes {
    const val RECORD_AUDIO = "android.permission.RECORD_AUDIO"
    const val CAMERA = "android.permission.CAMERA"
    const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val CHANGE_NETWORK_STATE = "android.permission.CHANGE_NETWORK_STATE"

    /** Microphone and camera types exist from API 30; on API 29 only connectedDevice is requested. */
    fun fgsTypesFor(granted: Set<String>, phoneCamera: Boolean, sdkInt: Int = Build.VERSION.SDK_INT): Int {
        var types = 0
        if (BLUETOOTH_CONNECT in granted || CHANGE_NETWORK_STATE in granted) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        if (sdkInt >= Build.VERSION_CODES.R) {
            if (RECORD_AUDIO in granted) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (phoneCamera && CAMERA in granted) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return types
    }

    /** The phone camera may be used for frames (so the service needs the camera type). */
    fun usesPhoneCamera(phoneCameraFallback: Boolean, frameMode: FrameMode): Boolean =
        phoneCameraFallback && (frameMode == FrameMode.AUTO || frameMode == FrameMode.PHONE)

    /**
     * Type used only to satisfy the startForegroundService contract before stopping on a failed start:
     * connectedDevice needs CHANGE_NETWORK_STATE, a normal permission that is always granted.
     */
    const val FAILED_START_TYPE: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

    /** The session needs the microphone; without it the service is not started. */
    fun canStart(granted: Set<String>): Boolean = RECORD_AUDIO in granted
}
