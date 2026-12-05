package dev.openvalet.glasses.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** Battery exemption helpers (Samsung kills background services aggressively). */
object BatteryOptimization {
    fun isIgnoring(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false

    @SuppressLint("BatteryLife")
    fun requestIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))

    /** Samsung Device care → Battery, where "Never sleeping apps" lives; null on other phones. */
    fun samsungSleepingAppsIntent(ctx: Context): Intent? {
        val intent = Intent().setComponent(
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        )
        return intent.takeIf { it.resolveActivity(ctx.packageManager) != null }
    }
}
