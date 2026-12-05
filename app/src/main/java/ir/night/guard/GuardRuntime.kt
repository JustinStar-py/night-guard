package ir.night.guard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide lazy runtime holding serialized background executors and the shared coordinator.
 * Avoids unbounded raw threads and guarantees main-thread responsiveness.
 */
object GuardRuntime {
    @Volatile
    private var coordinatorInstance: PolicyCoordinator? = null

    @Volatile
    var focusService: FocusAccessibilityService? = null

    val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** Serializes all DPM, SharedPreferences, PackageManager, and PBKDF2 work off the UI thread. */
    val policyExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "guard-policy").apply { isDaemon = true }
        }
    }

    /** Isolates slow network or Private DNS calls so they never block local policy transitions. */
    val networkExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "guard-network").apply { isDaemon = true }
        }
    }

    fun coordinator(context: Context): PolicyCoordinator {
        return coordinatorInstance ?: synchronized(this) {
            coordinatorInstance ?: PolicyCoordinator(context.applicationContext).also {
                coordinatorInstance = it
            }
        }
    }

    fun isUserUnlocked(context: Context): Boolean {
        val userManager = context.getSystemService(UserManager::class.java)
        return userManager?.isUserUnlocked == true
    }
}