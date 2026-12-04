package ir.yazd.guard

/**
 * Deterministic policy core implemented entirely in Kotlin.
 * No JNI, NDK, Rust or internet required to evaluate these rules.
 * Caller supplies the clock and verified prayer time.
 */
object NativePolicy {
    const val available: Boolean = true
    const val NIGHT: Int = 1
    const val PRAYER_WINDOW: Int = 2
    const val GRACE_ACTIVE: Int = 4
    const val BLOCK_SELECTED: Int = 8
    const val NIGHT_KIOSK: Int = 16
    const val SETTINGS_ALLOWED: Int = 32

    @JvmStatic
    fun evaluate(
        nowSeconds: Long,
        noonSeconds: Long,
        yazdMinuteOfDay: Int,
        graceEndSeconds: Long,
        clockSuspect: Boolean
    ): Int {
        require(yazdMinuteOfDay in 0..1439) { "Invalid minute of day" }
        val isNight = yazdMinuteOfDay >= 23 * 60 || yazdMinuteOfDay < 5 * 60
        val isPrayerWindow = noonSeconds > 0L &&
            nowSeconds >= noonSeconds - 1800L && nowSeconds < noonSeconds + 1800L
        val isGrace = !clockSuspect && graceEndSeconds > nowSeconds
        var flags = 0
        if (isNight) flags = flags or NIGHT
        if (isPrayerWindow) flags = flags or PRAYER_WINDOW
        if (isGrace) flags = flags or GRACE_ACTIVE
        if (!isGrace) flags = flags or BLOCK_SELECTED
        if (isNight && !isGrace) flags = flags or NIGHT_KIOSK
        if (isPrayerWindow && !isNight && !clockSuspect) flags = flags or SETTINGS_ALLOWED
        return flags
    }

    @JvmStatic
    fun canStartGrace(
        nowSeconds: Long,
        previousGraceEndSeconds: Long,
        everUsed: Boolean,
        earliestReuseSeconds: Long,
        flags: Int,
        clockSuspect: Boolean
    ): Boolean {
        if (clockSuspect) return false
        if (previousGraceEndSeconds > nowSeconds) return false
        if (!everUsed) return true
        return nowSeconds >= earliestReuseSeconds && flags and SETTINGS_ALLOWED != 0
    }
}
