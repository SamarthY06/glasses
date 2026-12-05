package dev.openvalet.glasses.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Runtime permissions the session uses. */
object Permissions {
    /** Permissions to ask for on this device, most important first. */
    fun runtime(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Every permission (runtime + normal ones FGS types depend on) currently granted. */
    fun granted(ctx: Context): Set<String> =
        (runtime() + Manifest.permission.CHANGE_NETWORK_STATE)
            .filter { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
            .toSet()

    fun missingRuntime(ctx: Context): List<String> = runtime() - granted(ctx)
}
