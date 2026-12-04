package ir.yazd.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Registered for LOCKED_BOOT_COMPLETED; DPC restrictions themselves survive app restart. */
class BootAndAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread({
            try {
                val controller = PolicyCoordinator(context)
                controller.reconcile("boot-or-alarm:${intent.action}")
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
                    PrayerClock.refreshFromAviny(controller.store)
                    controller.reconcile("prayer-refresh")
                }
            } catch (e: Exception) {
                Log.e("BootAndAlarm", "Reconciliation failed", e)
            } finally {
                pending.finish()
            }
        }, "guard-boot").start()
    }
}
