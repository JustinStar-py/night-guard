package ir.night.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Session-scoped specialUse Foreground Service (raises OOM priority during active focus sessions)
 * and M5 persistent status notification provider on the existing night_sleep_guard_channel.
 */
class FocusForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val controller = GuardRuntime.coordinator(this)
            val snapshot = controller.snapshot(persistClock = false)
            val isKioskActive = controller.isKioskActive(snapshot)
            if (!isKioskActive) {
                Log.d(TAG, "FocusForegroundService started with no active session; stopping")
                stopSelf()
                return START_NOT_STICKY
            }
            val notification = buildStatusNotification(
                context = this,
                kioskActive = true,
                strictMode = controller.store.strictMode,
                armed = controller.store.armed
            )
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    STATUS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(STATUS_NOTIFICATION_ID, notification)
            }
            Log.i(TAG, "FocusForegroundService running (strict=${controller.store.strictMode})")
            return START_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "FocusForegroundService start failed", t)
            runCatching { GuardStore(applicationContext).recordError("FocusForegroundService", t) }
            stopSelf()
            return START_NOT_STICKY
        }
    }

    companion object {
        const val TAG = "GuardPolicy"
        const val CHANNEL_ID = "night_sleep_guard_channel"
        const val STATUS_NOTIFICATION_ID = 2001
        const val OPEN_APP_REQUEST_CODE = 2001

        fun ensureStatusChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.guard_status_channel, context.getString(R.string.app_name)),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "اعلان فعال بودن قفل شبانه و وضعیت سرویس پس‌زمینه"
            }
            manager.createNotificationChannel(channel)
        }

        fun buildStatusNotification(
            context: Context,
            kioskActive: Boolean,
            strictMode: Boolean,
            armed: Boolean
        ): Notification {
            ensureStatusChannel(context)
            val contentIntent = PendingIntent.getActivity(
                context,
                OPEN_APP_REQUEST_CODE,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = when {
                kioskActive && strictMode -> "جلسه تمرکز سخت‌گیرانه فعال است"
                kioskActive -> "جلسه تمرکز فعال است"
                armed -> "محافظ شبانه هایپر فوکوس آماده است"
                else -> "هایپر فوکوس"
            }
            val text = when {
                kioskActive && strictMode -> "قفل خودکار صفحه و محدودیت برنامه‌ها در حال اجراست"
                kioskActive -> "محدودیت برنامه‌ها در طول جلسه فعال است."
                else -> "قفل شبانه (۲۳ تا ۰۵) و برنامه‌های منتخب فعال است."
            }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_moon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(contentIntent)
                .build()
        }

        /**
         * Syncs the FGS (active during focus sessions only) and M5 status notification (when armed or in-session).
         * Defensively catches ForegroundServiceStartNotAllowedException on API 31+ background starts.
         */
        fun sync(context: Context, snapshot: GuardSnapshot, store: GuardStore, kioskActive: Boolean) {
            val app = context.applicationContext
            val manager = app.getSystemService(NotificationManager::class.java)
            val graceActive = snapshot.has(NativePolicy.GRACE_ACTIVE)
            val showArmedStatus = store.armed && !graceActive
            if (kioskActive) {
                val intent = Intent(app, FocusForegroundService::class.java)
                val started = runCatching {
                    app.startForegroundService(intent)
                    true
                }.getOrElse { t ->
                    Log.w(TAG, "Could not start FocusForegroundService from current state; falling back to status notification", t)
                    false
                }
                if (!started && manager != null) {
                    val notification = buildStatusNotification(
                        app,
                        kioskActive = true,
                        strictMode = store.strictMode,
                        armed = store.armed
                    )
                    runCatching { manager.notify(STATUS_NOTIFICATION_ID, notification) }
                }
                return
            }
            // Outside active focus sessions, stop the FGS so it does not run unnecessarily.
            runCatching { app.stopService(Intent(app, FocusForegroundService::class.java)) }
            if (showArmedStatus && manager != null) {
                // M5: keep persistent armed status notification visible on night_sleep_guard_channel.
                val notification = buildStatusNotification(
                    app,
                    kioskActive = false,
                    strictMode = store.strictMode,
                    armed = true
                )
                runCatching { manager.notify(STATUS_NOTIFICATION_ID, notification) }
                    .onFailure { Log.w(TAG, "Failed to post armed status notification", it) }
            } else {
                runCatching { manager?.cancel(STATUS_NOTIFICATION_ID) }
            }
        }
    }
}


