package ir.night.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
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

    private val bootCount by lazy { Settings.Global.getInt(de.contentResolver, Settings.Global.BOOT_COUNT, -1) }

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
            if (persist && kotlin.math.abs(end - wallEnd) > 1L) {
                commitEdit { putLong(KEY_TEST_LOCK_END, end) }
            }
            return end
        }

        // Old installations and the first read after a reboot only have a wall-clock deadline.
        val duration = prefs.getLong(KEY_SESSION_DURATION, NativePolicy.MAX_TEST_DURATION_MINUTES * 60L)
        val remaining = (wallEnd * 1000L - nowMillis).coerceIn(0L, duration * 1000L)
        val end = if (remaining == 0L) now else (nowMillis + remaining + 999L) / 1000L
        if (persist && remaining > 0L && bootCount >= 0) {
            commitEdit {
                putInt(KEY_SESSION_BOOT, bootCount)
                putLong(KEY_SESSION_ELAPSED_END, elapsed + remaining)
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
     * Detect gross rollback on the same boot, ignoring small NTP adjustments.
     * UI snapshot reads pass persistCheckpoint=false to avoid main-thread disk fsyncs unless
     * a brand-new rollback is detected.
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
        val suspicious = lastWall != 0L && sameBootLikely &&
            nowMillis + ROLLBACK_TOLERANCE_MS < lastWall + (elapsed - lastElapsed)
        val existing = prefs.getBoolean(KEY_CLOCK_SUSPECT, false)
        val result = existing || suspicious

        val shouldPersist = (suspicious && !existing) ||
            (persistCheckpoint && (lastWall == 0L || !sameBootLikely || elapsed - lastElapsed >= CHECKPOINT_INTERVAL_MS))
        if (shouldPersist) {
            commitEdit {
                putLong(KEY_LAST_WALL, nowMillis)
                putLong(KEY_LAST_ELAPSED, elapsed)
                putInt(KEY_CLOCK_BOOT, bootCount)
                putBoolean(KEY_CLOCK_SUSPECT, result)
            }
        }
        return result
    }

    /** Explicit owner-controlled reset of suspicion during a verified noon window. */
    @Synchronized
    fun clearClockAlert() {
        commitEdit {
            putBoolean(KEY_CLOCK_SUSPECT, false)
            putLong(KEY_LAST_WALL, System.currentTimeMillis())
            putLong(KEY_LAST_ELAPSED, SystemClock.elapsedRealtime())
            putInt(KEY_CLOCK_BOOT, bootCount)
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
        commitEdit {
            putLong(KEY_TEST_LOCK_END, end)
            putLong(KEY_SESSION_DURATION, durationSeconds)
            putInt(KEY_SESSION_BOOT, bootCount)
            putLong(KEY_SESSION_ELAPSED_END, SystemClock.elapsedRealtime() + durationSeconds * 1000L)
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
        }
    }

    private inline fun commitEdit(block: SharedPreferences.Editor.() -> Unit) {
        val editor = prefs.edit()
        editor.block()
        check(editor.commit()) { "Failed to persist guard policy metadata" }
    }

    companion object {
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"

        private const val ROLLBACK_TOLERANCE_MS = 5L * 60_000L
        private const val CHECKPOINT_INTERVAL_MS = 60_000L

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
        private const val KEY_TEST_LOCK_END = "test_lock_end_sec"
        private const val KEY_SESSION_DURATION = "session_duration_seconds"
        private const val KEY_SESSION_BOOT = "session_boot_count"
        private const val KEY_SESSION_ELAPSED_END = "session_end_elapsed_ms"
        private const val KEY_THEME_MODE = "theme_mode"
    }
}
