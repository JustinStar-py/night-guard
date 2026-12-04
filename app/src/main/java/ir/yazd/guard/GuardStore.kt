package ir.yazd.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Direct-boot-safe metadata: NEVER store the recovery password here.
 * Commit state synchronously before scheduling actions or returning success to the UI.
 */
class GuardStore(context: Context) {
    private val de = context.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences = de.getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)

    var armed: Boolean
        get() = prefs.getBoolean("armed", false)
        set(value) { check(prefs.edit().putBoolean("armed", value).commit()) }

    var everUsedRecovery: Boolean
        get() = prefs.getBoolean("ever_used", false)
        set(value) { check(prefs.edit().putBoolean("ever_used", value).commit()) }

    var graceEndSeconds: Long
        get() = prefs.getLong("grace_end_sec", 0L)
        set(value) { check(prefs.edit().putLong("grace_end_sec", value).commit()) }

    var earliestReuseSeconds: Long
        get() = prefs.getLong("earliest_reuse", 0L)
        set(value) { check(prefs.edit().putLong("earliest_reuse", value).commit()) }

    var lastNight: Boolean
        get() = prefs.getBoolean("last_night", false)
        set(value) { check(prefs.edit().putBoolean("last_night", value).commit()) }

    var adultSiteFilter: Boolean
        get() = prefs.getBoolean("adult_filter", false)
        set(value) { check(prefs.edit().putBoolean("adult_filter", value).commit()) }

    var adultFilterApplied: Boolean
        get() = prefs.getBoolean("adult_filter_applied", false)
        set(value) { check(prefs.edit().putBoolean("adult_filter_applied", value).commit()) }

    var selectedPackages: Set<String>
        get() = prefs.getStringSet("selected", emptySet())!!.toSet()
        set(value) { check(prefs.edit().putStringSet("selected", value.toSet()).commit()) }

    var suspendedPackages: Set<String>
        get() = prefs.getStringSet("suspended", emptySet())!!.toSet()
        set(value) { check(prefs.edit().putStringSet("suspended", value.toSet()).commit()) }

    var prayerDay: String
        get() = prefs.getString("prayer_day", "") ?: ""
        set(value) { check(prefs.edit().putString("prayer_day", value).commit()) }

    var prayerNoonSeconds: Long
        get() = prefs.getLong("prayer_noon", 0L)
        set(value) { check(prefs.edit().putLong("prayer_noon", value).commit()) }

    var prayerSource: String
        get() = prefs.getString("prayer_source", "offline") ?: "offline"
        set(value) { check(prefs.edit().putString("prayer_source", value).commit()) }

    /** Detect gross rollback on same boot, not tiny NTP clock corrections. */
    @Synchronized fun clockSuspect(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val elapsed = SystemClock.elapsedRealtime()
        val lastWall = prefs.getLong("last_wall", 0L)
        val lastElapsed = prefs.getLong("last_elapsed", 0L)
        val sameBootLikely = elapsed >= lastElapsed
        val suspicious = lastWall != 0L && sameBootLikely &&
            nowMillis + 5 * 60_000L < lastWall + (elapsed - lastElapsed)
        // Sticky alert until manually investigated; reboot must not silently clear suspicion.
        val existing = prefs.getBoolean("clock_suspect", false)
        check(prefs.edit().putLong("last_wall", nowMillis)
            .putLong("last_elapsed", elapsed)
            .putBoolean("clock_suspect", existing || suspicious).commit())
        return existing || suspicious
    }

    /** Only explicit owner-controlled reset of suspicion during a safe test/unlock. */
    fun clearClockAlert() {
        check(prefs.edit().putBoolean("clock_suspect", false)
            .putLong("last_wall", System.currentTimeMillis())
            .putLong("last_elapsed", SystemClock.elapsedRealtime()).commit())
    }

    fun startGrace(nowSeconds: Long) {
        val end = Math.addExact(nowSeconds, 48L * 60L * 60L)
        val dayOfExpiry = Instant.ofEpochSecond(end).atZone(PrayerClock.zone).toLocalDate()
        var day = dayOfExpiry
        var nextWindow = PrayerClock.estimatedNoon(day) - 1800L
        // Strictly NEXT window that starts AFTER expiry; no reuse in a noon
        // window already in progress when the 48h session ends.
        if (nextWindow <= end) {
            day = day.plusDays(1)
            nextWindow = PrayerClock.estimatedNoon(day) - 1800L
        }
        check(prefs.edit()
            .putBoolean("ever_used", true)
            .putLong("grace_end_sec", end)
            .putLong("earliest_reuse", nextWindow)
            .commit())
    }
}
