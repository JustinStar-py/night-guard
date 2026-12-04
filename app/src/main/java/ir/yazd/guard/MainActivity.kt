package ir.yazd.guard

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.UserManager
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Native Kotlin UI. Restrictive system policies require separate Device Owner provisioning. */
class MainActivity : Activity() {
    private lateinit var controller: PolicyCoordinator
    private lateinit var root: LinearLayout
    private var page = 0

    private val ink = Color.rgb(25, 36, 56)
    private val muted = Color.rgb(116, 129, 148)
    private val blue = Color.rgb(61, 101, 237)
    private val bg = Color.rgb(246, 248, 253)
    private val pale = Color.rgb(234, 240, 255)
    private val line = Color.rgb(234, 238, 245)
    private val green = Color.rgb(22, 158, 119)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = PolicyCoordinator(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        window.statusBarColor = bg
        window.navigationBarColor = Color.WHITE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!::controller.isInitialized) return
        val s = controller.reconcile("activity-resume")
        render()
        if (controller.isDeviceOwner && controller.store.armed &&
            s.has(NativePolicy.NIGHT_KIOSK)) {
            runCatching { startLockTask() }
        } else {
            runCatching { stopLockTask() }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun shape(color: Int, radius: Int = 18, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            stroke?.let { setStroke(dp(1), it) }
        }

    private fun text(label: String, size: Float, color: Int = ink, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = label
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
            includeFontPadding = true
            setLineSpacing(dp(3).toFloat(), 1.02f)
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD)
                else Typeface.create("sans-serif", Typeface.NORMAL)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

    private fun vertical(gap: Int = 0): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun card(parent: LinearLayout = root, fill: Int = Color.WHITE,
                     radius: Int = 22, padding: Int = 18, block: LinearLayout.() -> Unit) {
        val panel = vertical().apply {
            background = shape(fill, radius)
            setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
            elevation = dp(1).toFloat()
        }
        parent.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.block()
    }

    private fun space(target: LinearLayout, amount: Int) {
        target.addView(View(this), LinearLayout.LayoutParams(1, dp(amount)))
    }

    private fun pill(label: String, good: Boolean = true): TextView =
        text(label, 11f, if (good) green else Color.rgb(167, 106, 40), true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = shape(if (good) Color.rgb(230, 249, 241) else Color.rgb(255, 244, 227), 12)
        }

    private fun item(
        parent: LinearLayout, symbol: String, heading: String, detail: String,
        actionText: String, callback: () -> Unit, enabled: Boolean = true
    ) {
        val wrap = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(73)
        }
        val icon = text(symbol, 24f, blue, true).apply {
            gravity = Gravity.CENTER
            background = shape(pale, 14)
        }
        wrap.addView(icon, LinearLayout.LayoutParams(dp(47), dp(47)).apply { marginEnd = dp(12) })
        val label = vertical()
        label.addView(text(heading, 15.5f, ink, true))
        label.addView(text(detail, 12.5f, muted))
        wrap.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        val act = text(actionText, 12f, if (enabled) blue else muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = shape(if (enabled) pale else bg, 12)
        }
        wrap.addView(act)
        wrap.setOnClickListener { callback() }
        parent.addView(wrap)
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(View(this).apply { setBackgroundColor(line) },
            LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(10); bottomMargin = dp(10)
            })
    }

    private fun section(title: String, subtitle: String? = null) {
        root.addView(text(title, 18f, ink, true), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(13); bottomMargin = dp(4)
        })
        if (subtitle != null) root.addView(text(subtitle, 12f, muted),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun render() {
        val s = controller.snapshot()
        val night = controller.store.armed && s.has(NativePolicy.NIGHT_KIOSK)
        if (night) { renderNight(s); return }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.statusBarColor = bg
        window.navigationBarColor = Color.WHITE

        val outer = vertical().apply { setBackgroundColor(bg) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root = vertical().apply {
            setPadding(dp(20), dp(17), dp(20), dp(24))
        }
        scroll.addView(root)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        header()
        when (page) {
            0 -> home(s)
            1 -> protection(s)
            2 -> permissions()
            3 -> progress()
        }
        bottomNav(outer)
        setContentView(outer)
    }

    private fun header() {
        val head = row()
        val brand = text("✦", 27f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = shape(blue, 15)
        }
        head.addView(brand, LinearLayout.LayoutParams(dp(51), dp(51)).apply { marginEnd = dp(12) })
        val names = vertical()
        names.addView(text("محافظ یزد", 23f, ink, true))
        names.addView(text("آرامش بیشتر، تمرکز بهتر", 12.5f, muted))
        head.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill(if (controller.store.armed) "فعال" else "آزمایشی", controller.store.armed))
        root.addView(head, LinearLayout.LayoutParams(-1, dp(61)).apply { bottomMargin = dp(23) })
    }

    private fun home(s: GuardSnapshot) {
        val gradient = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(36, 61, 117), Color.rgb(69, 104, 230))).apply {
            cornerRadius = dp(26).toFloat()
        }
        val hero = vertical().apply {
            background = gradient
            setPadding(dp(22), dp(23), dp(22), dp(24))
        }
        hero.addView(text("☾  برنامه خواب", 16f, Color.rgb(218, 230, 255), true))
        space(hero, 10)
        hero.addView(text("۲۳:۰۰   —   ۰۵:۰۰", 29f, Color.WHITE, true))
        space(hero, 7)
        hero.addView(text(if (controller.store.armed)
            "قفل شب هر شب به‌صورت خودکار اجرا می‌شود."
        else "برای فعال‌کردن محافظ، ابتدا دسترسی‌ها را بررسی کن.",
            13f, Color.rgb(224, 233, 255)))
        space(hero, 15)
        val state = text(if (controller.isDeviceOwner) "حالت مدیریتی کامل: آماده"
            else "فعال‌سازی اولیه لازم است", 12f, Color.WHITE, true).apply {
            background = shape(Color.rgb(99, 129, 225), 12)
            setPadding(dp(13), dp(10), dp(13), dp(10))
        }
        hero.addView(state)
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(19) })

        if (s.clockSuspect) {
            card(fill = Color.rgb(255, 241, 233)) {
                addView(text("ساعت گوشی نیاز به بررسی دارد", 16f, Color.rgb(164, 76, 30), true))
                addView(text("ممکن است زمان قفل درست محاسبه نشود.", 13f, muted))
                if (s.has(NativePolicy.PRAYER_WINDOW)) {
                    item(this, "!", "تأیید ساعت", "با رمز فرد مورد اعتماد", "بررسی") { reviewClockAlert() }
                }
            }
        }
        section("دسترسی سریع", "کارهای ضروری، همیشه در دسترس")
        card {
            item(this, "☎", "تماس تلفنی", "با هر شماره‌ای تماس بگیر", "تماس") { dial() }
            divider(this)
            item(this, "✉", "ارسال پیامک", "ارسال مستقیم از داخل برنامه", "پیامک") { sms() }
            divider(this)
            item(this, "◷", "ساعت و آلارم", "تنظیم زنگ هشدار", "بازکردن") {
                safeStart(Intent(AlarmClock.ACTION_SET_ALARM))
            }
        }
        section("وضعیت امروز")
        card {
            item(this, "◉", "اذان ظهر یزد", timestamp(s.noonSeconds), "جزئیات") {
                alert("تنظیمات از ۳۰ دقیقه پیش از اذان ظهر تا ۳۰ دقیقه بعد از آن قابل تغییر هستند.")
            }
            divider(this)
            item(this, "▣", "برنامه‌های محدودشده",
                "${controller.store.selectedPackages.size} برنامه انتخاب شده", "مدیریت") {
                page = 1; render()
            }
        }
        card(fill = pale) {
            addView(text("دسترسی‌های لازم", 16f, ink, true))
            space(this, 6)
            addView(text("با یک لمس، مستقیم به تنظیمات اندروید برو.", 13f, muted))
            space(this, 10)
            buttonIn(this, "بررسی دسترسی‌ها", true) { page = 2; render() }
        }
    }

    private fun protection(s: GuardSnapshot) {
        section("قوانین محافظ", "این قوانین فقط در زمان مجاز قابل تغییر هستند")
        card {
            item(this, "☾", "قفل خواب", "هر شب ساعت ۲۳ تا ۰۵", "ثابت") {
                alert("قفل خواب از ساعت ۲۳ تا ۰۵ فعال می‌شود. تغییر قوانین فقط در پنجره ظهر امکان‌پذیر است.")
            }
            divider(this)
            item(this, "☀", "پنجره تنظیمات", "نیم ساعت قبل و بعد از اذان ظهر یزد", "اطلاعات") {
                alert("در این یک ساعت، قوانین قابل تغییرند؛ قفل‌ها خودکار خاموش نمی‌شوند.")
            }
            divider(this)
            item(this, "⌛", "آزادی اضطراری", if (s.has(NativePolicy.GRACE_ACTIVE))
                "فعال تا ${timestamp(controller.store.graceEndSeconds)}" else "۴۸ ساعت با رمز فرد مورد اعتماد", "رمز") {
                askRecovery()
            }
        }
        section("برنامه‌ها و سایت‌ها")
        card {
            item(this, "▦", "برنامه‌های منتخب", "${controller.store.selectedPackages.size} مورد", "انتخاب") {
                chooseApps()
            }
            divider(this)
            item(this, "◎", "فیلتر سایت‌های بزرگسالان",
                if (controller.store.adultSiteFilter) "درخواست فیلتر روشن است" else "خاموش", "تنظیم") {
                changeSiteFilter()
            }
            divider(this)
            item(this, "✧", "رمز فرد مورد اعتماد", "تعریف یا تغییر رمز ثابت", "تنظیم") {
                configureTrustedCode()
            }
        }
        if (!controller.store.armed) {
            card(fill = pale) {
                addView(text("شروع محافظت", 17f, ink, true))
                space(this, 5)
                addView(text("قبل از شروع، مجوزها و تماس اضطراری را آزمایش کن.", 13f, muted))
                space(this, 12)
                buttonIn(this, "شروع حالت سخت‌گیرانه", true) { confirmArm() }
            }
        } else {
            card {
                item(this, "↩", "خروج از مدیریت", "فقط در پنجره اذان ظهر", "درخواست") {
                    confirmRemoval()
                }
            }
        }
        if (!controller.canEdit(s) && controller.store.armed) {
            card(fill = Color.rgb(255, 247, 234)) {
                addView(text("تغییر تنظیمات فعلاً بسته است", 14f, Color.rgb(163, 106, 40), true))
                space(this, 6)
                addView(text("از نیم ساعت قبل تا نیم ساعت بعد از اذان ظهر می‌توانی قوانین را تغییر بدهی.", 12.5f, muted))
            }
        }
    }

    private fun permissions() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val receiver = ComponentName(this, GuardAdminReceiver::class.java)
        val admin = dpm.isAdminActive(receiver)
        val owner = dpm.isDeviceOwnerApp(packageName)
        val exact = Build.VERSION.SDK_INT < 31 || getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val smsPermission = checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        section("دسترسی‌های برنامه", "روی هر مورد بزن تا صفحه مربوط در گوشی باز شود")
        card {
            item(this, "♢", "مدیر دستگاه (Device Admin)",
                if (admin) "فعال شده" else "برای دسترسی پایه مدیریتی", if (admin) "فعال ✓" else "فعال‌کردن") {
                if (admin) alert("مدیر دستگاه فعال است. برای حالت سخت‌گیرانه‌تر، Device Owner جداگانه لازم است.")
                else requestDeviceAdmin()
            }
            divider(this)
            item(this, "▣", "مدیریت کامل (Device Owner)",
                if (owner) "روی این دستگاه فعال است" else "به راه‌اندازی ویژه نیاز دارد",
                if (owner) "فعال ✓" else "راهنما") { explainOwner() }
            divider(this)
            item(this, "◷", "زمان‌بندی دقیق",
                if (exact) "مجوز فعال است" else "برای شروع دقیق قفل ساعت ۲۳", if (exact) "فعال ✓" else "اجازه") {
                if (exact) alert("مجوز زمان‌بندی دقیق فعال است.")
                else safeStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:$packageName")))
            }
            divider(this)
            item(this, "⚡", "تنظیمات باتری",
                if (battery) "محدودیت پس‌زمینه برداشته شده" else "برای جلوگیری از بسته‌شدن برنامه",
                "بازکردن") { batterySettings() }
            divider(this)
            item(this, "✉", "اجازه ارسال پیامک",
                if (smsPermission) "فعال است" else "برای ارسال مستقیم پیامک", if (smsPermission) "فعال ✓" else "اجازه") {
                if (smsPermission) alert("اجازه ارسال پیامک فعال است.")
                else requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 21)
            }
            divider(this)
            item(this, "⚙", "صفحه اطلاعات برنامه", "مجوزها، باتری و تنظیمات پیشرفته", "تنظیمات") {
                appInfo()
            }
        }
        card(fill = pale) {
            addView(text("تفاوت دو حالت", 16f, ink, true))
            space(this, 6)
            addView(text("Device Admin با یک دکمه فعال می‌شود، اما جلوی همه روش‌های حذف را نمی‌گیرد. برای محافظت قوی‌تر باید گوشی جداگانه در حالت Device Owner راه‌اندازی شود.", 13.5f, muted))
        }
    }

    private fun progress() {
        section("پیشرفت من", "هر روز، یک قدم رو به جلو")
        val unlocked = getSystemService(UserManager::class.java).isUserUnlocked
        val p = if (unlocked) getSharedPreferences("habit", MODE_PRIVATE) else null
        val start = p?.getLong("start", System.currentTimeMillis()) ?: System.currentTimeMillis()
        if (p != null && !p.contains("start")) p.edit().putLong("start", start).apply()
        val days = Duration.ofMillis(System.currentTimeMillis() - start).toDays().coerceAtLeast(0)
        card(fill = pale) {
            val num = text("$days", 48f, blue, true).apply { gravity = Gravity.CENTER }
            addView(num)
            val desc = text("روز از شروع مسیر", 17f, ink, true).apply { gravity = Gravity.CENTER }
            addView(desc)
            space(this, 12)
            addView(text("این عدد برای کمک به پیگیری عادته، نه قضاوت‌کردن درباره خودت.", 13f, muted))
        }
        if (p != null) card {
            item(this, "↻", "شروع دوباره شمارنده", "با تأیید خودت", "شروع") {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("شروع دوباره")
                    .setMessage("شمارنده از امروز دوباره شروع شود؟")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("بله") { _, _ ->
                        p.edit().putLong("start", System.currentTimeMillis()).apply()
                        render()
                    }.show()
            }
        }
        card {
            item(this, "+", "کمک فوری", "آزادی ۴۸ ساعته با رمز ثابت", "ورود رمز") { askRecovery() }
        }
    }

    private fun bottomNav(outer: LinearLayout) {
        val bar = row().apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val labels = listOf("خانه", "محافظت", "دسترسی‌ها", "پیشرفت")
        val symbols = listOf("⌂", "♢", "⚙", "◉")
        for (i in 0..3) {
            val cell = vertical().apply {
                gravity = Gravity.CENTER
                background = if (page == i) shape(pale, 14) else shape(Color.WHITE, 14)
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            cell.addView(text(symbols[i], 22f, if (i == page) blue else muted, true).apply {
                gravity = Gravity.CENTER
            })
            cell.addView(text(labels[i], 11.5f, if (i == page) blue else muted, i == page).apply {
                gravity = Gravity.CENTER
            })
            cell.setOnClickListener { page = i; render() }
            bar.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(3)
            })
        }
        outer.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun renderNight(s: GuardSnapshot) {
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.decorView.systemUiVisibility = 0
        val outer = vertical().apply {
            setBackgroundColor(Color.BLACK)
            setPadding(dp(27), dp(35), dp(27), dp(35))
        }
        val top = text("☾", 72f, Color.rgb(119, 154, 231), true).apply { gravity = Gravity.CENTER }
        outer.addView(top, LinearLayout.LayoutParams(-1, 0, 1.2f))
        outer.addView(text("وقت استراحت است", 28f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
        })
        space(outer, 10)
        outer.addView(text("گوشی تا ساعت ۰۵:۰۰ محدود می‌ماند.", 15f,
            Color.rgb(174, 187, 206)).apply { gravity = Gravity.CENTER })
        space(outer, 18)
        nightButton(outer, "☎   تماس ضروری") { dial() }
        nightButton(outer, "✉   ارسال پیامک") { sms() }
        nightButton(outer, "◷   آلارم") { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) }
        nightButton(outer, "⌁   رمز فرد مورد اعتماد") { askRecovery() }
        space(outer, 28)
        outer.addView(text("تماس اضطراری اندروید همیشه باید در دسترس بماند.",
            12f, Color.rgb(143, 157, 177)).apply { gravity = Gravity.CENTER })
        outer.addView(View(this), LinearLayout.LayoutParams(1, 0, .6f))
        setContentView(outer)
    }

    private fun nightButton(parent: LinearLayout, label: String, callback: () -> Unit) {
        val b = text(label, 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = shape(Color.rgb(25, 34, 52), 16)
            setPadding(dp(16), dp(17), dp(16), dp(17))
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun buttonIn(parent: LinearLayout, label: String, primary: Boolean, callback: () -> Unit) {
        val b = text(label, 14f, if (primary) Color.WHITE else blue, true).apply {
            gravity = Gravity.CENTER
            background = shape(if (primary) blue else pale, 14)
            setPadding(dp(15), dp(14), dp(15), dp(14))
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2))
    }

    private fun requestDeviceAdmin() {
        val admin = ComponentName(this, GuardAdminReceiver::class.java)
        safeStart(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "برای قفل‌کردن صفحه و استفاده از امکانات مدیریتی، این دسترسی را فعال کن. این مجوز با Device Owner فرق دارد.")
        })
    }

    private fun explainOwner() {
        alert("حالت Device Owner را نمی‌شود مثل یک مجوز معمولی از داخل تنظیمات فعال کرد. این حالت هنگام راه‌اندازی ویژه یا پس از بازنشانی دستگاه تنظیم می‌شود. قبل از بازنشانی، از اطلاعات گوشی بکاپ بگیر و تماس اضطراری و بازیابی را آزمایش کن.")
    }

    private fun batterySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure { appInfo() }
    }

    private fun appInfo() {
        safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")))
    }

    private fun textInput(hint: String, password: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            inputType = if (password)
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }

    private fun reviewClockAlert() {
        val s = controller.snapshot()
        if (!s.has(NativePolicy.PRAYER_WINDOW) || s.has(NativePolicy.NIGHT)) {
            alert("بررسی ساعت فقط در پنجره ظهر انجام می‌شود.")
            return
        }
        val code = textInput("رمز فرد مورد اعتماد", password = true)
        AlertDialog.Builder(this).setTitle("بررسی هشدار زمان")
            .setMessage("اول مطمئن شو تاریخ و ساعت خودکار دستگاه صحیح است. این اقدام با رمز فرد مورد اعتماد انجام می‌شود.")
            .setView(code).setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید") { _, _ ->
                val pw = code.text.toString().toCharArray()
                try {
                    if (SecretStore(this).verify(pw)) {
                        controller.store.clearClockAlert()
                        controller.reconcile("clock-reverified")
                        render()
                    } else alert("رمز اشتباه است.")
                } finally { pw.fill('\u0000'); code.text.clear() }
            }.show()
    }

    private fun askRecovery() {
        if (!getSystemService(UserManager::class.java).isUserUnlocked) {
            alert("ابتدا قفل اولیه اندروید را باز کن. تماس اضطراری همچنان در دسترس است.")
            return
        }
        val code = textInput("رمز ثابت فرد مورد اعتماد", password = true)
        AlertDialog.Builder(this)
            .setTitle("فعال‌سازی آزادی ۴۸ ساعته")
            .setMessage("رمز را فقط یک بار برای این دوره می‌توان استفاده کرد. حذف برنامه آزاد نمی‌شود.")
            .setView(code)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید") { _, _ ->
                val pwd = code.text.toString().toCharArray()
                try { alert(controller.redeemTrustedCode(pwd)) }
                finally { pwd.fill('\u0000'); code.text.clear(); render() }
            }.show()
    }

    private fun configureTrustedCode() {
        if (!controller.canEdit()) { alert("تغییر رمز فقط در پنجره ظهر مجاز است."); return }
        if (!getSystemService(UserManager::class.java).isUserUnlocked) {
            alert("بعد از بازکردن قفل اولیه دستگاه تلاش کن."); return
        }
        val input = textInput("رمز ثابت (حداقل ۱۲ کاراکتر)", password = true)
        AlertDialog.Builder(this).setTitle("تعریف رمز فرد مورد اعتماد")
            .setMessage("رمز را با یک کانال امن به فرد مورد اعتماد بسپار. رمز خام ذخیره نمی‌شود.")
            .setView(input).setNegativeButton("انصراف", null)
            .setPositiveButton("ثبت") { _, _ ->
                val data = input.text.toString().toCharArray()
                try {
                    SecretStore(this).configure(data)
                    alert("رمز به‌صورت هش مشتق‌شده ذخیره شد؛ متن اصلی رمز ذخیره نشده است.")
                } catch (e: Exception) { alert(e.message ?: "ثبت رمز ناموفق") }
                finally { data.fill('\u0000'); input.text.clear() }
            }.show()
    }

    private fun chooseApps() {
        if (!controller.canEdit()) { alert("این تنظیم فقط در ظهر قابل تغییر است."); return }
        val pm = packageManager
        @Suppress("DEPRECATION")
        val found = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != packageName && it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .distinctBy { it.packageName }
            .sortedBy { pm.getApplicationLabel(it).toString() }
        if (found.isEmpty()) { alert("برنامه شخص ثالثی پیدا نشد."); return }
        val labels = found.map { "${pm.getApplicationLabel(it)} (${it.packageName})" }.toTypedArray()
        val choices = BooleanArray(found.size) { found[it].packageName in controller.store.selectedPackages }
        AlertDialog.Builder(this).setTitle("برنامه‌های محدودشده در روز")
            .setMultiChoiceItems(labels, choices) { _, index, checked -> choices[index] = checked }
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                controller.store.selectedPackages = found.filterIndexed { i, _ -> choices[i] }.map { it.packageName }.toSet()
                controller.reconcile("selected-apps")
                render()
            }.show()
    }

    private fun changeSiteFilter() {
        if (!controller.canEdit()) { alert("فقط در پنجره ظهر قابل تغییر است."); return }
        AlertDialog.Builder(this).setTitle("فیلتر سایت‌ها با Private DNS")
            .setMessage("این گزینه از Cloudflare Families استفاده می‌کند، نه فهرست سفارشی سایت‌ها. ممکن است روی بعضی شبکه‌ها DNS کار نکند و اتصال اینترنت مختل شود. فیلتر کامل و غیرقابل دورزدن نیست.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton(if (controller.store.adultSiteFilter) "خاموش کن" else "روشن کن") { _, _ ->
                if (!controller.isDeviceOwner) {
                    alert("این فیلتر در نسخه اولیه به Device Owner نیاز دارد.")
                } else {
                    controller.store.adultSiteFilter = !controller.store.adultSiteFilter
                    controller.reconcile("dns-setting")
                    alert("درخواست تغییر DNS ثبت شد. وضعیت اعمال را بعد از اتصال شبکه بررسی کن.")
                    render()
                }
            }.show()
    }

    private fun confirmArm() {
        if (!controller.isDeviceOwner) {
            alert("برای سخت‌گیری واقعی باید گوشی در حالت Device Owner راه‌اندازی شود. نصب APK معمولی کافی نیست.")
            return
        }
        if (!SecretStore(this).isConfigured()) { alert("ابتدا رمز فرد مورد اعتماد را تعریف کن."); return }
        val alarm = getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && !alarm.canScheduleExactAlarms()) {
            alert("برای اجرای دقیق ساعت ۲۳، مجوز زمان‌بندی دقیق لازم است."); return
        }
        AlertDialog.Builder(this)
            .setTitle("تأیید فعال‌سازی حالت سخت‌گیرانه")
            .setMessage("فقط پس از گرفتن بکاپ، آزمایش تماس اضطراری و داشتن روش بازیابی مستقل ادامه بده. قفل خواب می‌تواند دسترسی را مختل کند؛ حذف کامل Device Owner ممکن است به راه‌اندازی مجدد دستگاه نیاز داشته باشد.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("فعال کن") { _, _ ->
                controller.store.armed = true
                controller.reconcile("manual-arm")
                render()
            }.show()
    }

    private fun confirmRemoval() {
        if (!controller.snapshot().has(NativePolicy.SETTINGS_ALLOWED)) {
            alert("حذف کامل فقط در پنجره ظهر مجاز است."); return
        }
        AlertDialog.Builder(this)
            .setTitle("خروج از مدیریت دستگاه و حذف برنامه")
            .setMessage("این مسیر در Android 16 آزمایشی است. آزادکردن Device Owner ممکن است موفق نشود و سیاست‌هایی در سیستم باقی بمانند. در صورت شکست، از روش بازیابی دستگاه کمک بگیر.")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("شروع خروج") { _, _ ->
                runCatching { stopLockTask() }
                if (controller.requestCompleteRemoval()) {
                    safeStart(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
                } else alert("خروج کامل در این رام تأیید نشد. برنامه را بی‌اجازه حذف نکردیم.")
            }.show()
    }

    private fun dial() {
        val input = textInput("شماره تماس (هر شماره)")
        input.inputType = InputType.TYPE_CLASS_PHONE
        AlertDialog.Builder(this).setTitle("تماس")
            .setView(input).setNegativeButton("انصراف", null)
            .setPositiveButton("باز کردن شماره‌گیر") { _, _ ->
                val number = input.text.toString().trim()
                if (number.isBlank()) return@setPositiveButton
                // Always use system dialer for emergency numbers. Never intercept emergency calls.
                safeStart(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
            }.show()
    }

    private fun sms() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 10, 24, 10)
        }
        val number = textInput("شماره گیرنده")
        number.inputType = InputType.TYPE_CLASS_PHONE
        val message = textInput("متن پیامک")
        message.isSingleLine = false
        message.minLines = 3
        panel.addView(number)
        panel.addView(message)
        AlertDialog.Builder(this).setTitle("ارسال پیامک")
            .setView(panel).setNegativeButton("انصراف", null)
            .setPositiveButton("ارسال") { _, _ ->
                val to = number.text.toString().trim()
                val body = message.text.toString()
                if (to.isBlank() || body.isBlank()) { alert("شماره و متن را کامل کن."); return@setPositiveButton }
                if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), 21)
                    alert("مجوز پیامک را بده و دوباره ارسال را انتخاب کن.")
                    return@setPositiveButton
                }
                try {
                    @Suppress("DEPRECATION")
                    val manager = SmsManager.getDefault()
                    val parts = manager.divideMessage(body)
                    if (parts.size > 1) manager.sendMultipartTextMessage(to, null, parts, null, null)
                    else manager.sendTextMessage(to, null, body, null, null)
                    alert("درخواست ارسال به سرویس پیامک تحویل داده شد؛ رسید تحویل تأیید نشده است.")
                } catch (e: Exception) {
                    alert("ارسال مستقیم ناموفق: ${e.message}")
                }
            }.show()
    }

    private fun timestamp(seconds: Long): String {
        if (seconds <= 0) return "نامشخص"
        return DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.forLanguageTag("fa-IR"))
            .withZone(PrayerClock.zone).format(Instant.ofEpochSecond(seconds))
    }

    private fun safeStart(intent: Intent) {
        try { startActivity(intent) }
        catch (e: Exception) { alert("بازکردن این قابلیت در حالت فعلی مجاز یا ممکن نیست: ${e.message}") }
    }

    private fun alert(message: String) {
        AlertDialog.Builder(this).setMessage(message).setPositiveButton("باشه", null).show()
    }
}
