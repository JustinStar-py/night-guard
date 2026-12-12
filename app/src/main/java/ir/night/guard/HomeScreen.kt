package ir.night.guard

import java.time.*

val week = List(7) { DayOfWeek.SATURDAY.plus(it.toLong()) }
val dayNames = listOf("شنبه", "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه")
fun Plan.summary() = (if (days.size == 7) "هر روز" else week.filter { it in days }
    .joinToString("، ") { dayNames[week.indexOf(it)] }) + "  ·  " +
    if (type == PlanType.PHONE_LOCK) "قفل گوشی" else "قفل ${packages.size} برنامه".fa()

fun ProtectionSnapshot.preview(): String = buildString {
    if (activePlans.isNotEmpty()) appendLine("اجرای فوری طرح " + activePlans.joinToString { it.name })
    val guards = occurrences.filter { planStates[it.plan.id] == PlanState.GUARD && it.guardStart <= now }
    if (guards.isNotEmpty()) appendLine("ورود به گارد " + guards.joinToString { it.plan.name })
    if (lockHoursActive) appendLine("اکنون در ساعت‌های قفل هستی.")
    if (GuardRuntime.focusService == null) appendLine("دسترسی‌پذیری متصل نیست و محدودیت‌ها ممکن است اجرا نشوند.")
}

fun MainActivity.home(s: ProtectionSnapshot) {
    body.addView(label("هایپر فوکوس", 28))
    card {
        val on = s.settings.masterEnabled
        addView(toggle("محافظت کلی", on, s.canDisableMaster) {
            val next = s.settings.copy(masterEnabled = !on)
            val preview = PlanEngine.evaluate(controller.plans, next, s.now)
            confirm(if (on) "اجرای همهٔ طرح‌ها متوقف شود؟" else preview.preview() +
                "از شروع گارد تا پایان طرح، محافظت کلی قفل می‌شود. روشن شود؟") {
                change { controller.updateSettings(next, s.settings) }
            }
        })
        if (!s.canDisableMaster) addView(label("در گارد یا هنگام اجرای طرح و تایمر، تغییر محافظت کلی قفل است.", tint = palette.guard))
        if (GuardRuntime.focusService == null || !exact()) {
            addView(action("بررسی دسترسی‌ها") { select(2) })
        } else addView(label("دسترسی‌پذیری و زمان‌بندی دقیق آماده‌اند", tint = palette.active))
    }
    if (s.phoneLockActive) focus(s)
    s.nextPlan?.let { next ->
        card {
            addView(row().apply {
                addView(art(R.drawable.pixel_moon, 76))
                flex(column().apply {
                    addView(label("طرح بعدی", tint = palette.accent))
                    addView(label(next.plan.name, 23))
                    val day = dayNames[week.indexOf(next.start.atZone(PolicyClock.zone).dayOfWeek)]
                    addView(label("$day، ساعت ${clock(next.start)}"))
                })
            })
            val minutes = (Duration.between(s.now, next.start).seconds + 59) / 60
            addView(label("${minutes / 60} ساعت و ${minutes % 60} دقیقه دیگر".fa(), tint = palette.subtle))
            addView(progress(16 - (minutes / 90).toInt().coerceIn(0, 16), 16))
        }
    }
    body.addView(row().apply {
        flex(label("طرح‌های من", 22))
        addView(action("＋ طرح جدید", true, !s.timerActive) { editor(null) })
    })
    if (controller.plans.isEmpty()) card {
        addView(art(R.drawable.pixel_plan, 116))
        addView(label("اولین طرح را برای قفل گوشی یا برنامه‌ها بساز."))
    }
    controller.plans.sortedWith(compareByDescending<Plan> { s.planStates[it.id] }
        .thenBy { s.nextStarts[it.id]?.start }).forEach { p ->
        card {
            val editable = s.canEditPlan(p.id)
            addView(toggle(p.name, p.enabled, editable) { savePreview(p.copy(enabled = !p.enabled), p) })
            addView(label(("${p.startTime} تا ${p.endTime}" + if (p.endTime < p.startTime) " روز بعد" else "").fa(), 21))
            addView(label(p.summary(), tint = palette.subtle))
            val (status, color) = when (s.planStates[p.id]) {
                PlanState.ACTIVE -> "فعال" to palette.active
                PlanState.GUARD -> "در گارد" to palette.guard
                PlanState.SCHEDULED -> "زمان‌بندی‌شده" to palette.accent
                else -> "خاموش" to palette.subtle
            }
            addView(label(status + if (p.strict) "  ·  سخت‌گیرانه" else "", tint = color))
            if (editable) addView(action("ویرایش طرح") { editor(p) })
            else addView(label(if (s.timerActive) "ویرایش در زمان تایمر قفل است." else
                "ویرایش تا پایان طرح در ساعت " + clock(s.occurrences.first { it.plan.id == p.id }.end) + " قفل است."))
        }
    }
}
