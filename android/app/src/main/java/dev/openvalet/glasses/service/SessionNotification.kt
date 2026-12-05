package dev.openvalet.glasses.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.openvalet.glasses.MainActivity
import dev.openvalet.glasses.R

/** The `glasses_session` channel, the ongoing session notification and its actions. */
object SessionNotification {
    const val CHANNEL_ID = "glasses_session"
    const val NOTIFICATION_ID = 7717
    const val FAILURE_NOTIFICATION_ID = 7718

    const val ACTION_TALK = "dev.openvalet.glasses.action.TALK"
    const val ACTION_STOP_TALKING = "dev.openvalet.glasses.action.STOP_TALKING"
    const val ACTION_STOP = "dev.openvalet.glasses.action.STOP"
    const val ACTION_REFRESH_TYPES = "dev.openvalet.glasses.action.REFRESH_TYPES"

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = ctx.getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    /** [busy] = a turn is open, so the primary action is "Stop talking" instead of "Talk". */
    fun build(ctx: Context, text: String, busy: Boolean): Notification {
        ensureChannel(ctx)
        val primary = if (busy) {
            NotificationCompat.Action(0, ctx.getString(R.string.notification_action_stop_talking), action(ctx, ACTION_STOP_TALKING, 1))
        } else {
            NotificationCompat.Action(0, ctx.getString(R.string.notification_action_talk), action(ctx, ACTION_TALK, 2))
        }
        return NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp(ctx))
            .addAction(primary)
            .addAction(0, ctx.getString(R.string.notification_action_stop), action(ctx, ACTION_STOP, 3))
            .build()
    }

    fun buildStartFailed(ctx: Context): Notification {
        ensureChannel(ctx)
        return NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.notification_start_failed_title))
            .setContentText(ctx.getString(R.string.notification_start_failed_text))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
    }

    private fun action(ctx: Context, action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            ctx,
            requestCode,
            Intent(ctx, GlassesSessionService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun openApp(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
