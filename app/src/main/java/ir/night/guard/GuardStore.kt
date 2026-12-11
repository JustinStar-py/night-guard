package ir.night.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.time.Instant

/**
 * Direct-boot-safe metadata: NEVER store the recovery password here.
 * Critical state transitions commit synchronously before scheduling or returning success.
 */
class GuardStore(context: Context) {
    private val de = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences = de.getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)

    var armed: Boolean
        get() = prefs.getBoolean(KEY_ARMED, false)
        set(value) = commitEdit { putBoolean(KEY_ARMED, value) }

    var strictMode: Boolean
        get() = prefs.getBoolean("strict_screen_lock", false)
        set(value) = commitEdit { putBoolean("strict_screen_lock", value) }

    var rejectCalls: Boolean
        get() = prefs.getBoolean("reject_focus_calls", false)
        set(value) = commitEdit { putBoolean("reject_focus_calls", value) }

    var muteMessages: Boolean
        get() = prefs.getBoolean("mute_focus_messages", false)
        set(value) = commitEdit { putBoolean("mute_focus_messages", value) }

    var messageRuleId: String?
        get() = prefs.getString("message_rule_id", null)
        set(value) = commitEdit { putString("message_rule_id", value) }

    var everUsedRecovery: Boolean
        get() = prefs.getBoolean(KEY_EVER_USED, false)
        set(value) = commitEdit { putBoolean(KEY_EVER_USED, value) }

    var graceEndSeconds: Long
        get() = prefs.getLong(KEY_GRACE_END, 0L)
        set(value) = commitEdit { putLong(KEY_GRACE_END, value) }

    var earliestReuseSeconds: Long
        get() = prefs.getLong(KEY_EARLIEST_REUSE, 0L)
        set(value) = commitEdit { putLong(KEY_EARLIEST_REUSE, value) }

    var selectedPackages: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED, emptySet()).orEmpty().toSet()
        set(value) = commitEdit { putStringSet(KEY_SELECTED, value.toSet()) }

    var prayerDay: String
        get() = prefs.getString(KEY_PRAYER_DAY, "") ?: ""
        set(value) = commitEdit { putString(KEY_PRAYER_DAY, value) }

    var prayerNoonSeconds: Long
        get() = prefs.getLong(KEY_PRAYER_NOON, 0L)
        set(value) = commitEdit { putLong(KEY_PRAYER_NOON, value) }

    var prayerSource: String
        get() = prefs.getString(KEY_PRAYER_SOURCE, "offline") ?: "offline"
        set(value) = commitEdit { putString(KEY_PRAYER_SOURCE, value) }

    val lastErrorSummary: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)

    val lastHeartbeatMillis: Long
        get() = prefs.getLong(KEY_LAST_HEARTBEAT_MS, 0L)

    private val bootCount by lazy { Settings.Global.getInt(de.contentResolver, Settings.Global.BOOT_COUNT, -1) }

    /** Persist uncaught Throwable diagnostics without ever crashing the caller. */
    @Synchronized
    fun recordError(source: String, throwable: Throwable) {
        val summary = "${System.currentTimeMillis()}|$source|${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}"
            .take(320)
        runCatching {
            prefs.edit()
                .putString(KEY_LAST_ERROR, summary)
                .putLong(KEY_LAST_ERROR_MS, System.currentTimeMillis())
                .apply()
        }
    }

    /** Persist heartbeat timestamp for post-mortem death triage. */
    @Synchronized
    fun recordHeartbeat(nowMillis: Long = System.currentTimeMillis(), focusAlive: Boolean) {
        runCatching {
            prefs.edit()
                .putLong(KEY_LAST_HEARTBEAT_MS, nowMillis)
                .putBoolean(KEY_LAST_HEARTBEAT_FOCUS_ALIVE, focusAlive)
                .apply()
        }
    }

    /** Project elapsed time onto the current clock for display and the next alarm. */
    @Synchronized
    fun sessionEndSeconds(nowMillis: Long, persist: Boolean = false): Long {
        val wallEnd = prefs.getLong(KEY_TEST_LOCK_END, 0L)
        if (wallEnd == 0L) return 0L
        val now = nowMillis / 1000L
        val elapsed = SystemClock.elapsedRealtime()
        val onSameBoot = bootCount >= 0 && prefs.getInt(KEY_SESSION_BOOT, -1) == bootCount
        if (onSameBoot) {
            val remaining = prefs.getLong(KEY_SESSION_ELAPSED_END, 0L) - elapsed
            val end = if (remaining <= 0L) now else (nowMillis + remaining + 999L) / 1000L
            if (persist) {
                val shouldUpdateWall = kotlin.math.abs(end - wallEnd) > 1L
                val savedRemaining = prefs.getLong(KEY_SESSION_REMAINING_MS, -1L)
                val clampedRemaining = remaining.coerceAtLeast(0L)
                val shouldUpdateRemaining = savedRemaining < 0L || kotlin.math.abs(savedRemaining - clampedRemaining) >= 15_000L
                if (shouldUpdateWall || shouldUpdateRemaining) {
                    commitEdit {
                        if (shouldUpdateWall) putLong(KEY_TEST_LOCK_END, end)
                        if (shouldUpdateRemaining) putLong(KEY_SESSION_REMAINING_MS, clampedRemaining)
                    }
                }
            }
            return end
        }

        // M4: after a reboot, guard against clock-forward bypass using checkpointed remaining time and clockSuspect.
        val duration = prefs.getLong(KEY_SESSION_DURATION, NativePolicy.MAX_TEST_DURATION_MINUTES * 60L)
        val durationMs = duration * 1000L
        val wallRemaining = (wallEnd * 1000L - nowMillis).coerceIn(0L, durationMs)
        val savedRemaining = prefs.getLong(KEY_SESSION_REMAINING_MS, -1L)
        val suspect = prefs.getBoolean(KEY_CLOCK_SUSPECT, false)
        val remaining = when {
            suspect -> if (savedRemaining > 0L) savedRemaining.coerceAtMost(durationMs) else durationMs
            wallRemaining == 0L && savedRemaining > 0L && elapsed < savedRemaining -> {
                val lastWall = prefs.getLong(KEY_LAST_WALL, 0L)
                val jumpedForward = lastWall > 0L && (nowMillis - lastWall) > (savedRemaining + CLOCK_TOLERANCE_MS)
                if (jumpedForward) {
                    Log.w(TAG, "Test lock reboot clock-forward detected; preserving remaining=${savedRemaining}ms")
                    savedRemaining.coerceAtMost(durationMs)
                } else {
                    0L
                }
            }
            else -> wallRemaining
        }
        val end = if (remaining == 0L) now else (nowMillis + remaining + 999L) / 1000L
        if (persist && remaining > 0L && bootCount >= 0) {
            commitEdit {
                putInt(KEY_SESSION_BOOT, bootCount)
                putLong(KEY_SESSION_ELAPSED_END, elapsed + remaining)
                putLong(KEY_SESSION_REMAINING_MS, remaining)
                putLong(KEY_TEST_LOCK_END, end)
            }
        }
        return end
    }

    // Persisted UI theme preference; defaults to dark Liquid Glass theme
    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_DARK) ?: THEME_DARK
        set(value) = commitEdit { putString(KEY_THEME_MODE, value) }

    fun savePrayerTime(day: String, noonSeconds: Long, source: String) {
        commitEdit {
            putString(KEY_PRAYER_DAY, day)
            putLong(KEY_PRAYER_NOON, noonSeconds)
            putString(KEY_PRAYER_SOURCE, source)
        }
    }

    /**
     * C1: Detect gross clock rollback OR forward jump on the same boot (and cross-boot rollback),
     * ignoring small NTP adjustments.
     * UI snapshot reads pass persistCheckpoint=false to avoid main-thread disk fsyncs unless
     * a brand-new tamper event is detected.
     */
    @Synchronized
    fun clockSuspect(
        nowMillis: Long = System.currentTimeMillis(),
        persistCheckpoint: Boolean = true
    ): Boolean {
        val elapsed = SystemClock.elapsedRealtime()
        val lastWall = prefs.getLong(KEY_LAST_WALL, 0L)
        val lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, 0L)
        val checkpointBoot = prefs.getInt(KEY_CLOCK_BOOT, -1)
        val sameBootLikely = elapsed >= lastElapsed &&
            (bootCount < 0 || checkpointBoot < 0 || checkpointBoot == bootCount)

        val expectedWall = lastWall + (elapsed - lastElapsed)
        val sameBootRollback = lastWall != 0L && sameBootLikely &&
            nowMillis + CLOCK_TOLERANCE_MS < expectedWall
        val sameBootForwardJump = lastWall != 0L && sameBootLikely &&
            nowMillis - CLOCK_TOLERANCE_MS > expectedWall
        val crossBootRollback = lastWall != 0L && !sameBootLikely &&
            nowMillis + CLOCK_TOLERANCE_MS < lastWall

        val suspicious = sameBootRollback || sameBootForwardJump || crossBootRollback
        val existing = prefs.getBoolean(KEY_CLOCK_SUSPECT, false)
        val result = existing || suspicious

        if (suspicious && !existing) {
            Log.w(
                TAG,
                "Clock tamper detected: rollback=$sameBootRollback forward=$sameBootForwardJump " +
                    "crossBootRollback=$crossBootRollback now=$nowMillis expected=$expectedWall"
            )
        }

        val shouldPersist = (suspicious && !existing) ||
            (persistCheckpoint && (lastWall == 0L || !sameBootLikely || elapsed - lastElapsed >= CHECKPOINT_INTERVAL_MS))
        if (shouldPersist) {
            commitEdit {
                putLong(KEY_LAST_WALL, nowMillis)
                putLong(KEY_LAST_ELAPSED, elapsed)
                putInt(KEY_CLOCK_BOOT, bootCount)
                putBoolean(KEY_CLOCK_SUSPECT, result)
                if (suspicious && !existing) {
                    putLong(KEY_CLOCK_SUSPECT_ELAPSED, elapsed)
                    putInt(KEY_CLOCK_SUSPECT_BOOT, bootCount)
                }
            }
        }
        return result
    }

    /**
     * M2: Legitimate timezone change does not move UTC epoch. Auto-clear clockSuspect
     * only if UTC remained within tolerance of the monotonic expectation.
     */
    @Synchronized
    fun onTimezoneChanged(nowMillis: Long = System.currentTimeMillis()) {
        val elapsed = SystemClock.elapsedRealtime()
        val lastWall = prefs.getLong(KEY_LAST_WALL, 0L)
        val lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, 0L)
        val checkpointBoot = prefs.getInt(KEY_CLOCK_BOOT, -1)
        val sameBootLikely = elapsed >= lastElapsed &&
            (bootCount < 0 || checkpointBoot < 0 || checkpointBoot == bootCount)
        if (lastWall != 0L && sameBootLikely) {
            val expectedWall = lastWall + (elapsed - lastElapsed)
            val utcStable = kotlin.math.abs(nowMillis - expectedWall) <= CLOCK_TOLERANCE_MS
            if (utcStable && prefs.getBoolean(KEY_CLOCK_SUSPECT, false)) {
                Log.i(TAG, "Auto-clearing clockSuspect on legitimate timezone change (UTC stable)")
                clearClockAlert(nowMillis)
            }
        }
    }

    /**
     * M2: Recover from clockSuspect automatically after a verified online noon sync once the clock
     * has remained monotonic for at least RECOVERY_STABLE_MS without reopening a tamper hole.
     */
    @Synchronized
    fun maybeClearClockAlertAfterVerifiedNoon(nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!prefs.getBoolean(KEY_CLOCK_SUSPECT, false)) return false
        if (prayerSource == "offline" || prayerNoonSeconds <= 0L) return false
        val nowSeconds = nowMillis / 1000L
        val today = Instant.ofEpochMilli(nowMillis).atZone(PrayerClock.zone).toLocalDate().toString()
        if (prayerDay != today) return false
        val inNoonWindow = nowSeconds >= prayerNoonSeconds - NativePolicy.PRAYER_WINDOW_HALF_SECONDS &&
            nowSeconds < prayerNoonSeconds + NativePolicy.PRAYER_WINDOW_HALF_SECONDS
        if (!inNoonWindow) return false

        val elapsed = SystemClock.elapsedRealtime()
        val suspectBoot = prefs.getInt(KEY_CLOCK_SUSPECT_BOOT, -1)
        val suspectElapsed = prefs.getLong(KEY_CLOCK_SUSPECT_ELAPSED, 0L)
        val stableLongEnough = (bootCount >= 0 && suspectBoot >= 0 && suspectBoot != bootCount ||
            (elapsed - suspectElapsed) >= RECOVERY_STABLE_MS)
        if (!stableLongEnough) return false

        val lastWall = prefs.getLong(KEY_LAST_WALL, 0L)
        val lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, 0L)
        val checkpointBoot = prefs.getInt(KEY_CLOCK_BOOT, -1)
        val sameBoot = elapsed >= lastElapsed && (bootCount < 0 || checkpointBoot < 0 || checkpointBoot == bootCount)
        if (lastWall != 0L && sameBoot && kotlin.math.abs(nowMillis - (lastWall + (elapsed - lastElapsed))) > CLOCK_TOLERANCE_MS) {
            return false
        }

        Log.i(TAG, "Auto-clearing clockSuspect during verified online noon window (day=$today, source=$prayerSource)")
        clearClockAlert(nowMillis)
        return true
    }

    /** Explicit owner-controlled reset of suspicion during a verified noon window. */
    @Synchronized
    fun clearClockAlert(nowMillis: Long = System.currentTimeMillis()) {
        commitEdit {
            putBoolean(KEY_CLOCK_SUSPECT, false)
            putLong(KEY_LAST_WALL, nowMillis)
            putLong(KEY_LAST_ELAPSED, SystemClock.elapsedRealtime())
            putInt(KEY_CLOCK_BOOT, bootCount)
            remove(KEY_CLOCK_SUSPECT_ELAPSED)
            remove(KEY_CLOCK_SUSPECT_BOOT)
        }
    }

    @Synchronized
    fun startGrace(nowSeconds: Long) {
        val end = Math.addExact(nowSeconds, NativePolicy.GRACE_DURATION_SECONDS)
        val dayOfExpiry = Instant.ofEpochSecond(end).atZone(PrayerClock.zone).toLocalDate()
        var day = dayOfExpiry
        var nextWindow = PrayerClock.estimatedNoon(day) - NativePolicy.PRAYER_WINDOW_HALF_SECONDS
        // Strictly NEXT window that starts AFTER expiry; no reuse in a noon
        // window already in progress when the 48h session ends.
        if (nextWindow <= end) {
            day = day.plusDays(1)
            nextWindow = PrayerClock.estimatedNoon(day) - NativePolicy.PRAYER_WINDOW_HALF_SECONDS
        }
        commitEdit {
            putBoolean(KEY_EVER_USED, true)
            putLong(KEY_GRACE_END, end)
            putLong(KEY_EARLIEST_REUSE, nextWindow)
        }
    }

    // Persists test lock expiry epoch seconds synchronously
    @Synchronized
    fun startTestLock(nowSeconds: Long, durationSeconds: Long): Long {
        val end = Math.addExact(nowSeconds, durationSeconds)
        val durationMs = durationSeconds * 1000L
        commitEdit {
            putLong(KEY_TEST_LOCK_END, end)
            putLong(KEY_SESSION_DURATION, durationSeconds)
            putInt(KEY_SESSION_BOOT, bootCount)
            putLong(KEY_SESSION_ELAPSED_END, SystemClock.elapsedRealtime() + durationMs)
            putLong(KEY_SESSION_REMAINING_MS, durationMs)
        }
        return end
    }

    @Synchronized
    fun clearTestLock() {
        commitEdit {
            remove(KEY_TEST_LOCK_END)
            remove(KEY_SESSION_DURATION)
            remove(KEY_SESSION_BOOT)
            remove(KEY_SESSION_ELAPSED_END)
            remove(KEY_SESSION_REMAINING_MS)
        }
    }

    private inline fun commitEdit(block: SharedPreferences.Editor.() -> Unit) {
        val editor = prefs.edit()
        editor.block()
        check(editor.commit()) { "Failed to persist guard policy metadata" }
    }

    companion object {
        private const val TAG = "GuardPolicy"
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"

        private const val CLOCK_TOLERANCE_MS = 5L * 60_000L
        private const val CHECKPOINT_INTERVAL_MS = 60_000L
        private const val RECOVERY_STABLE_MS = 60L * 60_000L

        private const val KEY_ARMED = "armed"
        private const val KEY_EVER_USED = "ever_used"
        private const val KEY_GRACE_END = "grace_end_sec"
        private const val KEY_EARLIEST_REUSE = "earliest_reuse"
        private const val KEY_SELECTED = "selected"
        private const val KEY_PRAYER_DAY = "prayer_day"
        private const val KEY_PRAYER_NOON = "prayer_noon"
        private const val KEY_PRAYER_SOURCE = "prayer_source"
        private const val KEY_LAST_WALL = "last_wall"
        private const val KEY_LAST_ELAPSED = "last_elapsed"
        private const val KEY_CLOCK_BOOT = "clock_checkpoint_boot"
        private const val KEY_CLOCK_SUSPECT = "clock_suspect"
        private const val KEY_CLOCK_SUSPECT_ELAPSED = "clock_suspect_elapsed"
        private const val KEY_CLOCK_SUSPECT_BOOT = "clock_suspect_boot"
        private const val KEY_TEST_LOCK_END = "test_lock_end_sec"
        private const val KEY_SESSION_DURATION = "session_duration_seconds"
        private const val KEY_SESSION_BOOT = "session_boot_count"
        private const val KEY_SESSION_ELAPSED_END = "session_end_elapsed_ms"
        private const val KEY_SESSION_REMAINING_MS = "session_remaining_ms"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LAST_ERROR = "diag_last_error"
        private const val KEY_LAST_ERROR_MS = "diag_last_error_ms"
        private const val KEY_LAST_HEARTBEAT_MS = "diag_last_heartbeat_ms"
        private const val KEY_LAST_HEARTBEAT_FOCUS_ALIVE = "diag_last_heartbeat_focus_alive"
    }
}
