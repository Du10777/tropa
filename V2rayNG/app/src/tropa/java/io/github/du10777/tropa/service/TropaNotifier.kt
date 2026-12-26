package io.github.du10777.tropa.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.R
import io.github.du10777.tropa.data.AppUpdates
import io.github.du10777.tropa.ui.main.TropaMainActivity

/** Silent notifications: losing and regaining the connection, a new Tropa version (own channels, no sound). */
object TropaNotifier {
    private const val CHANNEL_ID = "tropa_connection"
    private const val NOTIFICATION_ID = 4201
    private const val UPDATE_CHANNEL_ID = "tropa_updates"
    private const val UPDATE_NOTIFICATION_ID = 4202
    private const val ROAMING_NOTIFICATION_ID = 4203
    private const val WIFI_NOTIFICATION_ID = 4204
    private const val CAPTCHA_NOTIFICATION_ID = 4205
    private const val RESTORED_TIMEOUT_MS = 10_000L

    fun notifyLost(context: Context) =
        post(context, CHANNEL_ID, NOTIFICATION_ID, context.getString(R.string.tropa_notify_lost_title), context.getString(R.string.tropa_notify_lost_text), timeoutMs = null)

    fun notifyRestored(context: Context) = post(
        context, CHANNEL_ID, NOTIFICATION_ID,
        context.getString(R.string.tropa_notify_restored_title), context.getString(R.string.tropa_notify_restored_text),
        timeoutMs = RESTORED_TIMEOUT_MS,
    )

    /** Opens the main screen, which offers the update; "What's new" opens the release list. */
    fun notifyUpdate(context: Context, version: String) = post(
        context, UPDATE_CHANNEL_ID, UPDATE_NOTIFICATION_ID,
        context.getString(R.string.tropa_update_notify_title), context.getString(R.string.tropa_update_notify_text, version),
        timeoutMs = null,
    ) { builder ->
        val releases = PendingIntent.getActivity(
            context,
            UPDATE_NOTIFICATION_ID + 100,
            Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdates.RELEASES_PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(0, context.getString(R.string.tropa_update_changelog), releases)
    }

    /** Traffic stopped in roaming; opens the main screen, which asks whether to go on. */
    fun notifyRoaming(context: Context) = post(
        context, CHANNEL_ID, ROAMING_NOTIFICATION_ID,
        context.getString(R.string.tropa_roaming_notify_title), context.getString(R.string.tropa_roaming_notify_text),
        timeoutMs = null,
    )

    fun cancelRoaming(context: Context) {
        NotificationManagerCompat.from(context).cancel(ROAMING_NOTIFICATION_ID)
    }

    /** "Is this Wi-Fi unlimited?" with both answers; a tap opens the main screen, which asks too. */
    fun askWifi(context: Context, key: String) = post(
        context, CHANNEL_ID, WIFI_NOTIFICATION_ID,
        context.getString(R.string.tropa_wifi_question), context.getString(R.string.tropa_wifi_notify_text),
        timeoutMs = null,
    ) { builder ->
        fun answer(limited: Boolean) = PendingIntent.getBroadcast(
            context,
            WIFI_NOTIFICATION_ID * 10 + if (limited) 1 else 0,
            Intent(context, TropaServiceEventsReceiver::class.java)
                .setAction(TropaServiceEventsReceiver.ACTION_WIFI_ANSWER)
                .putExtra("key", key)
                .putExtra("limited", limited),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.tropa_wifi_notify_text)))
        builder.addAction(0, context.getString(R.string.tropa_wifi_unlimited), answer(limited = false))
        builder.addAction(0, context.getString(R.string.tropa_wifi_limited), answer(limited = true))
    }

    /** VK asks for a captcha (CaptchaNotice): a tap opens the captcha screen. */
    fun notifyCaptcha(context: Context) = post(
        context, CHANNEL_ID, CAPTCHA_NOTIFICATION_ID,
        context.getString(R.string.tropa_captcha_notify_title), context.getString(R.string.tropa_captcha_notify_text),
        timeoutMs = null,
        open = Intent(context, io.github.du10777.tropa.ui.captcha.TropaCaptchaActivity::class.java),
    )

    fun cancelCaptcha(context: Context) {
        NotificationManagerCompat.from(context).cancel(CAPTCHA_NOTIFICATION_ID)
    }

    fun cancelWifi(context: Context) {
        NotificationManagerCompat.from(context).cancel(WIFI_NOTIFICATION_ID)
    }

    fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        cancelRoaming(context)
        cancelWifi(context)
        cancelCaptcha(context)
    }

    private fun post(
        context: Context,
        channel: String,
        id: Int,
        title: String,
        text: String,
        timeoutMs: Long?,
        open: Intent = Intent(context, TropaMainActivity::class.java),
        extra: (NotificationCompat.Builder) -> Unit = {},
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context, channel)
        val openIntent = PendingIntent.getActivity(
            context,
            id,
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .apply { if (timeoutMs != null) setTimeoutAfter(timeoutMs) }
            .also(extra)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (e: SecurityException) {
            // Notifications were revoked meanwhile: nothing to show.
        }
    }

    private fun ensureChannel(context: Context, channel: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(channel) != null) return
        val name = context.getString(if (channel == UPDATE_CHANNEL_ID) R.string.tropa_update_channel else R.string.tropa_notify_channel)
        manager.createNotificationChannel(
            NotificationChannel(channel, name, NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }
}
