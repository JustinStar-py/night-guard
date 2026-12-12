package ir.night.guard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.text.InputType
import android.widget.LinearLayout
import android.net.Uri
import android.provider.AlarmClock
import android.view.Gravity

fun MainActivity.focus(s: ProtectionSnapshot) {
    card {
        addView(art(R.drawable.pixel_lock, 92))
        addView(label("وقتِ تمرکز", 26).apply { gravity = Gravity.CENTER })
        if (s.timerActive) addView(counter(s))
        addView(label(s.release()?.let { "گوشی تا ساعت ${clock(it)} محدود می‌ماند." }
            ?: "طرح‌های پیوسته گوشی را محدود کرده‌اند."))
        addView(action("تماس ضروری") { dial() })
        addView(action("ارسال پیامک") { sms() })
        addView(action("آلارم") { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) })
    }
}

private fun MainActivity.dial() {
    val input = field("شماره تماس (یا خالی برای شماره‌گیر)")
    input.inputType = InputType.TYPE_CLASS_PHONE
    dialog()
            .setTitle("تماس")
            .setView(input)
            .setNegativeButton("انصراف", null)
            .setNeutralButton("شماره‌گیر سیستم") { _, _ ->
                safeStart(Intent(Intent.ACTION_DIAL))
            }
            .setPositiveButton("باز کردن شماره‌گیر") { _, _ ->
                val number = input.text.toString().trim()
                // Always use system dialer for calls and emergency numbers. Never intercept emergency calls.
                val intent = if (number.isBlank()) {
                    Intent(Intent.ACTION_DIAL)
                } else {
                    Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
                }
                safeStart(intent)
            }.show()
}

private fun MainActivity.sms() {
    val panel = column().apply {
        setPadding(dp(20), dp(12), dp(20), dp(4))
    }
    val number = field("شماره گیرنده").apply {
        inputType = InputType.TYPE_CLASS_PHONE
    }
    val message = field("متن پیامک").apply {
        isSingleLine = false
        minLines = 3
        gravity = Gravity.TOP or Gravity.RIGHT
    }
    panel.addView(number, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    panel.addView(message, LinearLayout.LayoutParams(-1, -2))
    dialog()
            .setTitle("ارسال پیامک")
            .setView(panel)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ارسال") { _, _ ->
                val to = number.text.toString().trim()
                val body = message.text.toString()
                if (to.isBlank() || body.isBlank()) {
                    alert("شماره و متن را کامل کن.")
                    return@setPositiveButton
                }
                if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 21)
                    alert("مجوز پیامک را بده و دوباره ارسال را انتخاب کن.")
                    return@setPositiveButton
                }
                try {
                    val manager = if (Build.VERSION.SDK_INT >= 31) {
                        getSystemService(SmsManager::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        SmsManager.getDefault()
                    } ?: error("سرویس پیامک در دسترس نیست")
                    val parts = manager.divideMessage(body)
                    if (parts.size > 1) {
                        manager.sendMultipartTextMessage(to, null, parts, null, null)
                    } else {
                        manager.sendTextMessage(to, null, body, null, null)
                    }
                    alert("درخواست ارسال به سرویس پیامک تحویل داده شد؛ رسید تحویل تأیید نشده است.")
                } catch (e: Exception) {
                    alert("ارسال مستقیم ناموفق: ${e.message}")
                }
            }.show()
}

