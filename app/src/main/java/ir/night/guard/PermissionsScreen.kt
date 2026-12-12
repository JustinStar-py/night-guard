package ir.night.guard

import android.Manifest
import android.app.*
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings

fun MainActivity.exact() = Build.VERSION.SDK_INT < 31 ||
    getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

fun MainActivity.permissions() {
    val connected = GuardRuntime.focusService != null
    val notices = getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    val battery = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
    card {
        val count = listOf(connected, exact(), notices, battery).count { it }
        addView(label("دسترسی‌ها  ·  $count از ۴".fa(), 22))
        addView(progress(count, 4))
        addView(action(if (connected) "دسترسی‌پذیری متصل است" else "اتصال دسترسی‌پذیری") {
            confirm(getString(R.string.focus_accessibility_description)) {
                safeStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        if (!exact()) {
            addView(label("بدون زمان‌بندی دقیق، اجرای طرح ممکن است با تأخیر شروع یا تمام شود.", tint = palette.guard))
            addView(action("اجازهٔ زمان‌بندی دقیق") {
                if (Build.VERSION.SDK_INT >= 31) safeStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            })
        } else addView(label("زمان‌بندی دقیق آماده است"))
        addView(action(if (notices) "تنظیمات اعلان‌ها" else "فعال‌سازی اعلان‌ها") {
            if (!notices && Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 22)
            else safeStart(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        })
        addView(action(if (battery) "باتری بدون محدودیت" else "تنظیمات باتری") { batterySettings() })
    }
}

private fun MainActivity.batterySettings() {
    val pm = getSystemService(PowerManager::class.java)
    val ignoringBattery = pm?.isIgnoringBatteryOptimizations(packageName) == true
    val alarm = getSystemService(AlarmManager::class.java)
    val exactAlarmMissing = Build.VERSION.SDK_INT >= 31 && alarm?.canScheduleExactAlarms() == false
    val isXiaomi = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
        Build.BRAND.equals("POCO", ignoreCase = true) ||
        Build.BRAND.equals("Redmi", ignoreCase = true)
    if (!ignoringBattery) {
        val openedDirect = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
            true
        }.getOrDefault(false)
        if (openedDirect && !isXiaomi && !exactAlarmMissing) return
    }
    val steps = ArrayList<String>()
    if (!ignoringBattery) {
        steps.add("۱. بهینه‌سازی باتری اندروید را برای هایپر فوکوس غیرفعال کن.")
    }
    if (exactAlarmMissing) {
        steps.add("• اجازه «زنگ‌ها و یادآورها» را فعال کن تا قفل دقیق باشد.")
    }
    if (isXiaomi) {
        steps.add("• در HyperOS/POCO: «شروع خودکار» را روشن کن.")
        steps.add("• در «اطلاعات برنامه‌ها»، صرفه‌جویی باتری را روی «بدون محدودیت» انتخاب کن.")
        steps.add("• در صفحه برنامه‌های اخیر، کارت هایپر فوکوس را نگه دار و آیکون قفل را بزن.")
        steps.add("• گزینه «توقف فعالیت برنامه در صورت استفاده نشدن» را خاموش کن.")
    } else if (steps.isEmpty()) {
        steps.add("• بهینه‌سازی باتری برای هایپر فوکوس غیرفعال است. در صورت نیاز، می‌توانی تنظیمات برنامه را بررسی کنی.")
    }
    val builder = dialog()
        .setTitle("تنظیمات پایداری و باتری")
        .setMessage(steps.joinToString("\n\n"))
        .setNegativeButton("بستن", null)
        .setPositiveButton(if (isXiaomi) "باز کردن شروع خودکار" else "اطلاعات برنامه") { _, _ ->
            if (isXiaomi) openHyperOsAutostart() else appInfo()
        }
    if (exactAlarmMissing && Build.VERSION.SDK_INT >= 31) {
        builder.setNeutralButton("اجازه زنگ دقیق") { _, _ ->
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            }.onFailure { appInfo() }
        }
    } else if (isXiaomi) {
        builder.setNeutralButton("صرفه‌جویی باتری") { _, _ ->
            openHyperOsBatterySaver()
        }
    }
    builder.show()
}

private fun MainActivity.openHyperOsAutostart() {
    val candidates = listOf(
        Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        ),
        Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
    )
    for (intent in candidates) {
        val started = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (started) return
    }
    appInfo()
}

private fun MainActivity.openHyperOsBatterySaver() {
    val intent = Intent().setComponent(
        ComponentName(
            "com.miui.powerkeeper",
            "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
        )
    ).putExtra("package_name", packageName)
        .putExtra("package_label", getString(R.string.app_name))
    val started = runCatching { startActivity(intent); true }.getOrDefault(false)
    if (!started) appInfo()
}

private fun MainActivity.appInfo() {
    safeStart(
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
    )
}
