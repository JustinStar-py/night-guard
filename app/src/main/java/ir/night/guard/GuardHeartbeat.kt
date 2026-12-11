package ir.night.guard

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * Always-armed liveness monitor using a separate INEXACT alarm while protection is active.
 * Never claims to restart or rebind FocusAccessibilityService (only system_server can bind it).
 * Detects silent death / revocation and notifies the user — never firing when protection is legitimately off.
 */
object GuardHeartbeat {
    private const val TAG = "GuardPolicy"
    const val ACTION = "ir.night.guard.HEARTBEAT_ALARM"
    const val ALERT_CHANNEL_ID = "night_sleep_guard_alert_channel"
    private const val REQUEST_CODE = 1003
    private const val ALERT_NOTIFICATION_ID = 2002
    private const val SESSION_INTERVAL_MS = 15L * 60_000L
    private const val ARMED_INTERVAL_MS = 30L * 60_000L

    private fun heartbeatIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun sync(context: Context, snapshot: GuardSnapshot, store: GuardStore, kioskActive: Boolean) {
        val shouldMonitor = kioskActive || store.armed
        if (!shouldMonitor) {
            cancel(context)
            cancelAlert(context)
            return
        }
        val intervalMs = if (kioskActive) SESSION_INTERVAL_MS else ARMED_INTERVAL_MS
        scheduleNext(context, intervalMs)

        // If protection is legitimately off (grace or settings-allowed window outside an active session),
        // or if the accessibility service is alive, make sure no stale warning notification remains.
        if (!shouldAlertWhenDead(snapshot, store, kioskActive) || GuardRuntime.focusService != null) {
            cancelAlert(context)
        }
    }

    fun onHeartbeatFired(context: Context, controller: PolicyCoordinator) {
        val focusAlive = GuardRuntime.focusService != null
        val enabledInSettings = isAccessibilityEnabledInSettings(context)
        controller.store.recordHeartbeat(focusAlive = focusAlive)
        Log.i(TAG, "Heartbeat fired: focusAlive=$focusAlive enabledInSettings=$enabledInSettings")

        val snapshot = controller.reconcile("heartbeat", forceApply = true)
        val kioskActive = controller.isKioskActive(snapshot)
        val expectProtection = shouldAlertWhenDead(snapshot, controller.store, kioskActive)

        if (expectProtection && (!focusAlive || !enabledInSettings)) {
            Log.w(
                TAG,
                "Heartbeat detected missing accessibility protection: focusAlive=$focusAlive " +
                    "enabledInSettings=$enabledInSettings kiosk=$kioskActive armed=${controller.store.armed}"
            )
            postProtectionStoppedAlert(context, enabledInSettings)
        } else {
            cancelAlert(context)
        }
    }

    private fun shouldAlertWhenDead(snapshot: GuardSnapshot, store: GuardStore, kioskActive: Boolean): Boolean {
        if (kioskActive) return true
        if (!store.armed) return false
        if (snapshot.has(NativePolicy.GRACE_ACTIVE)) return false
        if (snapshot.has(NativePolicy.SETTINGS_ALLOWED)) return false
        return true
    }

    private fun scheduleNext(context: Context, delayMs: Long) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = System.currentTimeMillis() + delayMs
        // Separate inexact alarm: does not set a status-bar alarm clock icon and survives Doze maintenance windows.
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, heartbeatIntent(context))
            Log.d(TAG, "Scheduled heartbeat in ${delayMs / 60_000L}m")
        }.onFailure { Log.w(TAG, "Failed to schedule heartbeat alarm", it) }
    }

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(heartbeatIntent(context))
    }

    fun ensureAlertChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "هشدار توقف محافظ",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "اطلاع‌رسانی در صورت غیرفعال یا متوقف شدن سرویس دسترسی هایپر فوکوس"
        }
        manager.createNotificationChannel(channel)
    }

    private fun postProtectionStoppedAlert(context: Context, enabledInSettings: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureAlertChannel(context)
        val targetIntent = if (!enabledInSettings) {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        } else {
            Intent(context, MainActivity::class.java)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        val contentIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE + 1,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (!enabledInSettings) {
            "سرویس دسترسی‌پذیری هایپر فوکوس غیرفعال شده است. برای ادامه محافظت، فقط دوباره آن را روشن کن."
        } else {
            "سرویس دسترسی‌پذیری هایپر فوکوس توسط سیستم متوقف شده است. برنامه را باز کن یا سرویس را مجدداً فعال کن."
        }
        val notification = Notification.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("محافظ هایپر فوکوس متوقف شده است")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        runCatching { manager.notify(ALERT_NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Failed to post heartbeat alert notification", it) }
    }

    fun cancelAlert(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(ALERT_NOTIFICATION_ID) }
    }

    private fun isAccessibilityEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val flat = ComponentName(context, FocusAccessibilityService::class.java).flattenToString()
        val shortFlat = ComponentName(context, FocusAccessibilityService::class.java).flattenToShortString()
        return enabled.split(':').any { it.equals(flat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true) }
    }
}
