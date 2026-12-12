package ir.night.guard

import java.time.Instant

fun String.fa() = map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")
fun clock(time: Instant) = time.atZone(PolicyClock.zone).toLocalTime().withSecond(0).withNano(0).toString().fa()
