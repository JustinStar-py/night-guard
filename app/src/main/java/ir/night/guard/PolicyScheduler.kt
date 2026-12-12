package ir.night.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

private const val TAG = "GuardPolicy"

object PolicyScheduler {
    const val ACTION = "ir.night.guard.POLICY_ALARM"
    private const val REQUEST_CODE = 1001
    private const val REQUEST_CODE_SHOW = 1002
    private const val FALLBACK_DELAY_MS = 60_000L

    @Volatile
    private var lastScheduledTriggerMs: Long = 0L

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun showIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context.applicationContext,
            REQUEST_CODE_SHOW,
            Intent(context.applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Ground-truth check against AlarmManager/PendingIntent table (not just in-memory cache). */
    fun hasPendingAlarm(context: Context): Boolean =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) != null

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(alarmIntent(context))
        lastScheduledTriggerMs = 0L
        Log.d(TAG, "Policy alarm cancelled")
    }

    /** Short fallback alarm armed in finally blocks if reconcile() throws before scheduling. */
    fun scheduleFallback(context: Context, delayMs: Long = FALLBACK_DELAY_MS) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = System.currentTimeMillis() + delayMs
        val pending = alarmIntent(context)
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            lastScheduledTriggerMs = triggerMs
            Log.w(TAG, "Scheduled fallback policy alarm in ${delayMs / 1000L}s")
        }.onFailure { Log.e(TAG, "Failed to schedule fallback alarm", it) }
    }

    fun scheduleNext(context: Context, s: ProtectionSnapshot, forceReschedule: Boolean = false) {
        val next = s.nextBoundary?.toEpochMilli()
        if (next == null) {
            cancel(context)
            return
        }
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val nowMs = System.currentTimeMillis()
        // Never trust lastScheduledTriggerMs if forceReschedule is true, trigger is past, or PendingIntent is absent.
        if (!forceReschedule &&
            lastScheduledTriggerMs == next &&
            lastScheduledTriggerMs > nowMs &&
            hasPendingAlarm(context)
        ) {
            return
        }
        val triggerMs = maxOf(next, nowMs + 1_000L)
        val pending = alarmIntent(context)
        try {
            if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
                alarm.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent(context)), pending)
                Log.i(TAG, "Scheduled boundary via setAlarmClock at $triggerMs (in ${(triggerMs - nowMs) / 1000L}s)")
            } else {
                Log.w(TAG, "Exact alarm permission absent; boundary falling back to setAndAllowWhileIdle at $triggerMs")
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            }
            lastScheduledTriggerMs = triggerMs
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not schedule alarm clock; falling back to setAndAllowWhileIdle", e)
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            lastScheduledTriggerMs = triggerMs
        }
    }
}
