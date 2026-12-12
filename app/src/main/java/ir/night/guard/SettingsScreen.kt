package ir.night.guard

import android.Manifest
import android.app.*
import android.app.role.RoleManager
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import java.time.Duration

fun MainActivity.settings(s: ProtectionSnapshot) {
    val config = s.settings
    val editable = s.canDisableMaster
    body.addView(label("تنظیمات", 28))
    card {
        addView(label("محافظت", 22))
        if (!editable) addView(label("تغییر محافظت در گارد و هنگام اجرای طرح یا تایمر قفل است.", tint = palette.guard))
        if (s.clockSuspect) addView(label("تغییر ساعت شناسایی شد. ساعت خودکار گوشی را بررسی کن.", tint = palette.guard))
        addView(label("ساعت‌های قفل" + if (s.lockHoursActive) "  ·  اکنون" else ""))
        addView(row().apply {
            flex(action("از ${config.lockHoursStart}".fa(), enabled = editable) {
                pickTime(config.lockHoursStart) { change { controller.updateSettings(config.copy(lockHoursStart = it), config) } }
            })
            flex(action("تا ${config.lockHoursEnd}".fa(), enabled = editable) {
                pickTime(config.lockHoursEnd) { change { controller.updateSettings(config.copy(lockHoursEnd = it), config) } }
            })
        })
        addView(label("این بازه فقط با محافظت کلی نمایش داده می‌شود. تنظیمات سیستم و حذف برنامه آزاد می‌مانند.", tint = palette.subtle))
        addView(toggle("رد تماس هنگام سخت‌گیری", config.rejectCalls, editable) {
            fun applyCalls() = change { controller.updateSettings(config.copy(rejectCalls = !config.rejectCalls), config) }
            val roles = getSystemService(RoleManager::class.java)
            val role = RoleManager.ROLE_CALL_SCREENING
            when {
                config.rejectCalls -> applyCalls()
                roles?.isRoleAvailable(role) != true -> alert("مدیریت تماس روی این گوشی در دسترس نیست.")
                !roles.isRoleHeld(role) -> safeStart(roles.createRequestRoleIntent(role))
                else -> dialog().setMessage("تماس‌هایی که اندروید برای بررسی می‌فرستد رد می‌شوند. مخاطبان ذخیره‌شده فقط با اجازه مخاطبین قابل بررسی‌اند.")
                    .setNeutralButton("اجازه مخاطبین") { _, _ -> requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 23) }
                    .setPositiveButton("روشن کن") { _, _ -> applyCalls() }.setNegativeButton("انصراف", null).show()
            }
        })
        addView(toggle("بی‌صدا کردن اعلان پیام‌ها", config.muteMessages, editable) {
            when {
                !config.muteMessages && Build.VERSION.SDK_INT < 35 -> alert("این قابلیت به اندروید ۱۵ یا جدیدتر نیاز دارد.")
                !config.muteMessages && getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted != true ->
                    safeStart(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                else -> change { controller.updateSettings(config.copy(muteMessages = !config.muteMessages), config) }
            }
        })
    }
    permissions()
    card {
        addView(label("ظاهر", 22))
        addView(toggle("تم روشن", palette.light, true) {
            change { store.themeMode = if (palette.light) GuardStore.THEME_DARK else GuardStore.THEME_LIGHT }
        })
        addView(toggle("کاهش حرکت‌ها", store.reducedMotion, true) { change { store.reducedMotion = !store.reducedMotion } })
    }
    card {
        if (GuardRuntime.isUserUnlocked(this@settings)) {
            val prefs = getSharedPreferences("habit", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val start = prefs.getLong("start", now)
            if (!prefs.contains("start")) prefs.edit().putLong("start", start).apply()
            val days = Duration.ofMillis(now - start).toDays().coerceAtLeast(0)
            addView(label("$days روز از شروع مسیر".fa(), 22))
            addView(progress(if (days == 0L) 0 else ((days - 1) % 7 + 1).toInt(), 7))
        }
        addView(label("هایپر فوکوس  ·  نسخهٔ ۰٫۳٫۵ بتا"))
        addView(label("با توقف برنامه، قطع دسترسی یا حذف آن ممکن است محدودیت‌ها اجرا نشوند. پاک کردن داده‌ها طرح‌ها را حذف می‌کند.", tint = palette.subtle))
    }
}
