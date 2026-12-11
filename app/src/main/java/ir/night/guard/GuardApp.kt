package ir.night.guard

import android.app.Application
import android.util.Log

/**
 * Lightweight Application entry point.
 * Logs previous process exit reasons (API 30+) on startup for crash/kill triage;
 * policy reconciliation and prayer refresh still run lazily on demand.
 */
class GuardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            GuardRuntime.logLastProcessExit(this)
        } catch (t: Throwable) {
            Log.w("GuardPolicy", "GuardApp exit-info log failed", t)
        }
    }
}
