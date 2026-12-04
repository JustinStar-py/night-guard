package ir.yazd.guard

import android.app.Application
import android.util.Log

class GuardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Do not block process startup on a network call.
        Thread({
            runCatching {
                val controller = PolicyCoordinator(this)
                controller.reconcile("app-start")
                PrayerClock.refreshFromAviny(controller.store)
                controller.reconcile("prayer-refresh")
            }.onFailure { Log.e("GuardApp", "Startup policy issue", it) }
        }, "guard-startup").start()
    }
}
