package ir.night.guard

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Reschedules focus boundaries after reboot, alarms, heartbeat, and clock changes. */
class BootAndAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val pending = goAsync()
        GuardRuntime.policyExecutor.execute {
            var reconciled = false
            try {
                Log.i(TAG, "Received broadcast: $action")
                GuardRuntime.logLastProcessExit(appContext)
                val controller = GuardRuntime.coordinator(appContext)
                if (action == Intent.ACTION_TIMEZONE_CHANGED) {
                    controller.store.onTimezoneChanged()
                }
                if (action == GuardHeartbeat.ACTION) {
                    GuardHeartbeat.onHeartbeatFired(appContext, controller)
                    reconciled = true
                    return@execute
                }
                val forceApply = action in FORCE_APPLY_ACTIONS
                controller.reconcile("boot-or-alarm:$action", forceApply = forceApply)
                reconciled = true
                if (shouldRefreshPrayer(appContext, action)) {
                    GuardRuntime.networkExecutor.execute {
                        runCatching {
                            if (PrayerClock.refreshOnline(controller.store)) {
                                GuardRuntime.policyExecutor.execute {
                                    runCatching { controller.reconcile("prayer-refresh") }
                                        .onFailure { Log.e(TAG, "Post-prayer reconcile failed", it) }
                                }
                            }
                        }.onFailure { Log.w(TAG, "Prayer refresh failed", it) }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Reconciliation failed for $action", t)
                runCatching { GuardStore(appContext).recordError("receiver:$action", t) }
            } finally {
                // Guarantee the alarm chain never dies even if reconcile() threw before scheduling.
                if (!reconciled) {
                    runCatching {
                        val store = GuardStore(appContext)
                        val needsAlarm = store.armed || store.sessionEndSeconds(System.currentTimeMillis(), persist = false) > 0L
                        if (needsAlarm && !PolicyScheduler.hasPendingAlarm(appContext)) {
                            PolicyScheduler.scheduleFallback(appContext)
                        }
                    }.onFailure { Log.e(TAG, "Fallback alarm arming failed", it) }
                }
                pending.finish()
            }
        }
    }

    private fun shouldRefreshPrayer(context: Context, action: String): Boolean {
        if (!GuardRuntime.isUserUnlocked(context)) return false
        return action == Intent.ACTION_BOOT_COMPLETED || action == PolicyScheduler.ACTION
    }

    companion object {
        private const val TAG = "BootAndAlarm"
        private val FORCE_APPLY_ACTIONS = setOf(
            PolicyScheduler.ACTION,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
    }
}
