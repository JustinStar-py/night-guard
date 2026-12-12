package ir.night.guard

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.*

enum class MotionTier { OFF, LITE, FULL }

class PixelTheme(val light: Boolean) {
    private fun color(dark: String, day: String) = Color.parseColor(if (light) day else dark)
    val background = color("#03050B", "#EDF2FF")
    val surface = color("#101726", "#FFFFFF")
    val inset = color("#172238", "#DFE9FF")
    val ink = color("#F2F5FF", "#102040")
    val subtle = color("#A7B5D1", "#465678")
    val accent = color("#8FAEFF", "#254FA9")
    val active = color("#50DBB3", "#00604A")
    val guard = color("#FFC66D", "#834500")
    val danger = color("#FF818C", "#AB1F39")
    val border = color("#293A58", "#BDCDEF")
}

fun MainActivity.dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()
fun MainActivity.box(color: Int) = GradientDrawable().also {
    it.setColor(color)
    it.cornerRadius = dp(8).toFloat()
    it.setStroke(dp(1), palette.border)
}
fun MainActivity.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
fun MainActivity.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
fun LinearLayout.flex(v: View) = addView(v, LinearLayout.LayoutParams(0, -2, 1f))
fun MainActivity.label(value: String, size: Int = 16, tint: Int = palette.ink) =
    TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(tint)
        if (size >= 20) typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(6), dp(5), dp(6), dp(5))
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textDirection = View.TEXT_DIRECTION_RTL
    }

fun MainActivity.action(title: String, primary: Boolean = false, enabled: Boolean = true,
                        click: () -> Unit) = Button(this).apply {
    text = title
    textSize = 16f
    isEnabled = enabled
    minimumHeight = dp(52)
    minimumWidth = dp(48)
    setTextColor(if (!enabled) palette.subtle else if (primary) palette.background else palette.accent)
    background = box(if (primary && enabled) palette.accent else palette.inset)
    setPadding(dp(6), dp(6), dp(6), dp(6))
    setOnClickListener { click() }
}

fun MainActivity.toggle(title: String, on: Boolean, enabled: Boolean, click: () -> Unit) =
    Switch(this).apply {
        text = title
        setTextColor(if (enabled) palette.ink else palette.subtle)
        textSize = 18f
        minimumHeight = dp(52)
        isChecked = on
        isEnabled = enabled
        setOnClickListener { isChecked = on; click() }
    }

fun MainActivity.art(id: Int, size: Int) = ImageView(this).apply {
    setImageResource(id)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { gravity = Gravity.CENTER }
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

fun MainActivity.card(content: LinearLayout.() -> Unit) {
    body.addView(column().apply {
        background = box(palette.surface)
        setPadding(dp(14), dp(12), dp(14), dp(14))
        content()
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
}
fun MainActivity.progress(filled: Int, count: Int) = row().apply {
    setPadding(0, dp(10), 0, dp(6))
    repeat(count) { i ->
        addView(View(context).apply { setBackgroundColor(if (i < filled) palette.accent else palette.border) },
            LinearLayout.LayoutParams(0, dp(8), 1f).apply { marginEnd = dp(3) })
    }
}
