package ir.night.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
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

    var everUsedRecovery: Boolean
        get() = prefs.getBoolean(KEY_EVER_USED, false)
        set(value) = commitEdit { putBoolean(KEY_EVER_USED, value) }

    var graceEndSeconds: Long
        get() = prefs.getLong(KEY_GRACE_END, 0L)
        set(value) = commitEdit { putLong(KEY_GRACE_END, value) }

    var earliestReuseSeconds: Long
        get() = prefs.getLong(KEY_EARLIEST_REUSE, 0L)
        set(value) = commitEdit { putLong(KEY_EARLIEST_REUSE, value) }

    var lastNight: Boolean
        get() = prefs.getBoolean(KEY_LAST_NIGHT, false)
        set(value) = commitEdit { putBoolean(KEY_LAST_NIGHT, value) }

    var adultSiteFilter: Boolean
        get() = prefs.getBoolean(KEY_ADULT_FILTER, false)
        set(value) = commitEdit { putBoolean(KEY_ADULT_FILTER, value) }

    var adultFilterApplied: Boolean
        get() = prefs.getBoolean(KEY_ADULT_FILTER_APPLIED, false)
        set(value) = commitEdit { putBoolean(KEY_ADULT_FILTER_APPLIED, value) }

    var selectedPackages: Set<String>
        get() = prefs.getStringSet(KEY_SELECTED, emptySet()).orEmpty().toSet()
        set(value) = commitEdit { putStringSet(KEY_SELECTED, value.toSet()) }

    var suspendedPackages: Set<String>
        get() = prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty().toSet()
        set(value) = commitEdit { putStringSet(KEY_SUSPENDED, value.toSet()) }

    var prayerDay: String
        get() = prefs.getString(KEY_PRAYER_DAY, "") ?: ""
        set(value) = commitEdit { putString(KEY_PRAYER_DAY, value) }

    var prayerNoonSeconds: Long
        get() = prefs.getLong(KEY_PRAYER_NOON, 0L)
        set(value) = commitEdit { putLong(KEY_PRAYER_NOON, value) }

    var prayerSource: String
        get() = prefs.getString(KEY_PRAYER_SOURCE, "offline") ?: "offline"
        set(value) = commitEdit { putString(KEY_PRAYER_SOURCE, value) }

    var testLockEndSeconds: Long
        get() = prefs.getLong(KEY_TEST_LOCK_END, 0L)
        set(value) = commitEdit { putLong(KEY_TEST_LOCK_END, value) }

    var testPoliciesApplied: Boolean
        get() = prefs.getBoolean(KEY_TEST_POLICIES_APPLIED, false)
        set(value) = commitEdit { putBoolean(KEY_TEST_POLICIES_APPLIED, value) }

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
        val sameBootLikely = elapsed >= lastElapsed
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
        }
        return end
    }

    // Clears test lock expiry without touching testPoliciesApplied so reconcile can tear down DPM state
    @Synchronized
    fun clearTestLock() {
        commitEdit {
            putLong(KEY_TEST_LOCK_END, 0L)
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
        private const val KEY_LAST_NIGHT = "last_night"
        private const val KEY_ADULT_FILTER = "adult_filter"
        private const val KEY_ADULT_FILTER_APPLIED = "adult_filter_applied"
        private const val KEY_SELECTED = "selected"
        private const val KEY_SUSPENDED = "suspended"
        private const val KEY_PRAYER_DAY = "prayer_day"
        private const val KEY_PRAYER_NOON = "prayer_noon"
        private const val KEY_PRAYER_SOURCE = "prayer_source"
        private const val KEY_LAST_WALL = "last_wall"
        private const val KEY_LAST_ELAPSED = "last_elapsed"
        private const val KEY_CLOCK_SUSPECT = "clock_suspect"
        private const val KEY_TEST_LOCK_END = "test_lock_end_sec"
        private const val KEY_TEST_POLICIES_APPLIED = "test_policies_applied"
        private const val KEY_THEME_MODE = "theme_mode"
    }
}
