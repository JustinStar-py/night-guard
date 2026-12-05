import ir.night.guard.NativePolicy

fun main() {
    fun flags(
        minute: Int,
        now: Long = 100000L,
        noon: Long = 100000L,
        grace: Long = 0L,
        suspect: Boolean = false
    ) = NativePolicy.evaluate(now, noon, minute, grace, suspect)

    for (m in listOf(0, 4 * 60 + 59, 23 * 60, 23 * 60 + 59)) {
        check(flags(m) and NativePolicy.NIGHT_KIOSK != 0)
    }
    for (m in listOf(5 * 60, 12 * 60, 22 * 60 + 59)) {
        check(flags(m) and NativePolicy.NIGHT_KIOSK == 0)
    }
    check(flags(12 * 60) and NativePolicy.SETTINGS_ALLOWED != 0)
    check(flags(12 * 60) and NativePolicy.BLOCK_SELECTED != 0)
    check(flags(12 * 60) and NativePolicy.GRACE_ACTIVE == 0)
    check(flags(23 * 60) and NativePolicy.SETTINGS_ALLOWED == 0)
    check(flags(12 * 60, 98200L) and NativePolicy.PRAYER_WINDOW != 0)
    check(flags(12 * 60, 101800L) and NativePolicy.PRAYER_WINDOW == 0)
    check(flags(12 * 60, grace = 200000L, suspect = true) and NativePolicy.GRACE_ACTIVE == 0)
    check(flags(23 * 60, grace = 200000L) and NativePolicy.NIGHT_KIOSK == 0)
    check(flags(23 * 60, grace = 200000L) and NativePolicy.BLOCK_SELECTED == 0)
    check(flags(12 * 60, noon = 0L) and NativePolicy.PRAYER_WINDOW == 0)

    check(!NativePolicy.canStartGrace(100000, 110000, true, 120000, flags(12 * 60), false))
    check(NativePolicy.canStartGrace(130000, 110000, true, 120000, flags(12 * 60), false))
    check(!NativePolicy.canStartGrace(130000, 110000, true, 120000, 0, false))
    check(!NativePolicy.canStartGrace(130000, 110000, true, 120000, flags(12 * 60), true))
    check(NativePolicy.canStartGrace(100000, 0, false, 0, 0, false))

    check(NativePolicy.expiryAlarmMillis(100, 99_700) == 100_000L)
    check(NativePolicy.expiryAlarmMillis(100, 100_000) == 100_001L)
    check(NativePolicy.expiryAlarmMillis(100, 100_200) == 100_201L)
    val display = NativePolicy::focusDisplay
    check(display(false, false, false, false) == NativePolicy.FocusDisplay.NORMAL)
    check(display(true, false, false, false) == NativePolicy.FocusDisplay.OVERLAY)
    check(display(true, true, false, false) == NativePolicy.FocusDisplay.LOCK_SCREEN)
    check(display(true, true, true, true) == NativePolicy.FocusDisplay.NORMAL)
    check(display(false, true, true, false) == NativePolicy.FocusDisplay.OVERLAY)
    check(display(false, true, false, false) == NativePolicy.FocusDisplay.NORMAL)
    println("Policy tests passed")
}