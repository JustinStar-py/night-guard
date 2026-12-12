package ir.night.guard

import android.app.TimePickerDialog
import android.view.View
import android.widget.*
import android.text.*
import java.time.LocalTime
import java.util.UUID

fun MainActivity.pickTime(time: LocalTime, done: (LocalTime) -> Unit) {
    TimePickerDialog(this, { _, h, m -> done(LocalTime.of(h, m)) }, time.hour, time.minute, true).show()
}

fun EditText.watch(update: () -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = update()
    })
}

fun MainActivity.savePreview(plan: Plan, original: Plan?, close: () -> Unit = {}) {
    try { plan.validate() } catch (e: IllegalArgumentException) {
        alert(e.message.orEmpty())
        return
    }
    val s = controller.snapshot()
    val preview = PlanEngine.evaluate(listOf(plan), s.settings, s.now)
    val details = when {
        !plan.enabled -> "طرح خاموش می‌ماند."
        !s.settings.masterEnabled -> "تا روشن کردن محافظت کلی اجرا نمی‌شود."
        else -> preview.preview()
    }
    val effect = when {
        plan.type == PlanType.APP_LOCK -> "فقط برنامه‌های انتخابی محدود می‌شوند."
        plan.strict -> "هنگام اجرا نمایشگر به‌طور خودکار قفل می‌شود."
        else -> "صفحهٔ تمرکز روی برنامه‌ها قرار می‌گیرد."
    }
    confirm("${plan.name}\n${plan.summary()}\n${plan.startTime} تا ${plan.endTime}\n$effect\n$details\nثبت شود؟".fa()) {
        close()
        change { controller.savePlan(plan, original) }
    }
}

fun MainActivity.editor(original: Plan?) {
    val p = original ?: Plan(UUID.randomUUID().toString(), "")
    val form = column().apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(dp(16), dp(8), dp(16), dp(16))
        setBackgroundColor(palette.surface)
    }
    val dialog = dialog().setTitle(if (original == null) "طرح جدید" else "ویرایش طرح")
        .setView(ScrollView(this).apply { addView(form) }).setNegativeButton("بازگشت", null).create()
    val name = field("نام طرح", p.name)
    var type = p.type
    var apps = p.packages
    var start = p.startTime
    var end = p.endTime
    fun option(title: String, on: Boolean) = CheckBox(this).apply {
        text = title
        setTextColor(palette.ink)
        isChecked = on
        minimumHeight = dp(48)
        textSize = 16f
    }
    val enabled = option("طرح روشن", p.enabled)
    val strict = option("قفل سخت‌گیرانه", p.strict)
    val guard = field("گارد به دقیقه", p.guardMinutes.toString().fa(), true)
    val days = week.mapIndexed { i, day -> option(dayNames[i], day in p.days) }
    val info = label("", tint = palette.guard)
    val time = row()
    fun refreshTime() {
        time.removeAllViews()
        time.flex(action("شروع  $start".fa()) { pickTime(start) { start = it; refreshTime() } })
        time.flex(action("پایان  $end".fa()) { pickTime(end) { end = it; refreshTime() } })
        val minutes = guard.text.toString().toLongOrNull()
        info.text = if (minutes == null || minutes !in 0L..120L) "گارد بین ۰ و ۱۲۰ دقیقه است."
        else {
            val at = start.minusMinutes(minutes)
            ("شروع گارد $at" + (if (at > start) " روز قبل" else "") +
                (if (end < start) "  ·  پایان در روز بعد" else "")).fa()
        }
    }
    fun selected() = "انتخاب برنامه‌ها  ·  ${apps.size}".fa()
    val pick = action(selected()) {}
    pick.setOnClickListener { appPicker(apps) { apps = it; pick.text = selected() } }
    val types = row()
    fun refreshType() {
        types.removeAllViews()
        for ((value, title) in listOf(PlanType.PHONE_LOCK to "قفل گوشی", PlanType.APP_LOCK to "قفل برنامه‌ها")) {
            types.flex(action(title, type == value) { type = value; refreshType() }.apply { isSelected = type == value })
        }
        pick.visibility = if (type == PlanType.APP_LOCK) View.VISIBLE else View.GONE
    }
    refreshType()
    refreshTime()
    guard.watch { refreshTime() }
    with(form) {
        addView(name)
        addView(enabled)
        addView(types)
        addView(pick)
        addView(label("زمان اجرا به وقت تهران"))
        addView(time)
        addView(label("روزهای شروع طرح"))
        addView(row().apply {
            listOf("هر روز", "روز کاری", "آخر هفته").forEachIndexed { i, title ->
                flex(action(title) { days.forEachIndexed { j, d -> d.isChecked = i == 0 || (j < 5) == (i == 1) } })
            }
        })
        days.chunked(2).forEach { group -> addView(row().apply { group.forEach { flex(it) } }) }
        addView(strict)
        addView(label("پنجرهٔ گارد به دقیقه"))
        addView(row().apply {
            for (n in listOf(0, 15, 30, 60, 120)) flex(action(n.toString().fa()) { guard.setText(n.toString().fa()) })
        })
        addView(guard)
        addView(info)
        addView(action("ذخیره طرح", true) {
            savePreview(p.copy(name = name.text.toString().trim(), enabled = enabled.isChecked, type = type,
                startTime = start, endTime = end, strict = strict.isChecked,
                guardMinutes = guard.text.toString().toIntOrNull() ?: -1,
                days = week.filterIndexed { i, _ -> days[i].isChecked }.toSet(),
                packages = if (type == PlanType.APP_LOCK) apps else emptySet()), original) { dialog.dismiss() }
        })
        if (original != null) addView(action("حذف طرح") {
            confirm("طرح ${p.name} حذف شود؟") {
                dialog.dismiss()
                change { controller.deletePlan(p) }
            }
        }.apply { setTextColor(palette.danger) })
    }
    dialog.show()
}
