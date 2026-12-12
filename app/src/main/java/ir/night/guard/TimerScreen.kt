package ir.night.guard

import android.text.InputType
import android.view.Gravity
import android.widget.EditText

fun countdownText(s: ProtectionSnapshot): String {
    val seconds = (s.timerRemainingMillis + 999) / 1000
    return "%02d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60).fa()
}

fun MainActivity.counter(s: ProtectionSnapshot) = label(countdownText(s), 44, palette.accent).also {
    it.gravity = Gravity.CENTER
    countdown = it
}

fun MainActivity.field(hintText: String, value: String = "", number: Boolean = false) =
    EditText(this).apply {
        if (number) {
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩")
            setRawInputType(InputType.TYPE_CLASS_NUMBER)
        }
        hint = hintText
        contentDescription = hintText
        setText(value)
        setTextColor(palette.ink)
        setHintTextColor(palette.subtle)
        minimumHeight = dp(52)
        setSingleLine()
    }

fun MainActivity.timer(s: ProtectionSnapshot) {
    body.addView(label("تایمر یک‌باره", 28))
    card {
        addView(art(R.drawable.pixel_timer, 156))
        if (s.timerActive) {
            addView(counter(s))
            addView(label("پایان تایمر در ساعت ${clock(s.now.plusMillis(s.timerRemainingMillis))}"))
            addView(action("دسترسی‌های ضروری") { select(0) })
        } else {
            val input = field("مدت به دقیقه", timerDraft, true)
            input.watch { timerDraft = input.text.toString() }
            addView(row().apply {
                for (n in listOf(5, 15, 30, 60)) flex(action(n.toString().fa()) { input.setText(n.toString().fa()) })
            })
            addView(label("مدت دلخواه، ۱ تا ۱۲۰ دقیقه"))
            addView(input)
            addView(label("گوشی تا پایان تایمر محدود می‌ماند. امکان لغو وجود ندارد."))
            addView(action("شروع تایمر", true) {
                val minutes = input.text.toString().toIntOrNull() ?: 0
                if (minutes !in 1..120) alert("مدت باید بین ۱ و ۱۲۰ دقیقه باشد.")
                else confirm(s.preview() + "قفل سخت‌گیرانه برای $minutes دقیقه شروع شود؟".fa()) {
                    change { controller.startTimer(minutes) }
                }
            })
        }
        if (s.activePlans.isNotEmpty()) addView(label("طرح‌های هم‌زمان\n" + s.activePlans.joinToString { it.name }))
    }
}
