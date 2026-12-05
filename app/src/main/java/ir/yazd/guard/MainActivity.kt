package ir.yazd.guard

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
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

    private var dayShell: LinearLayout? = null
    private var dayScroll: ScrollView? = null
    private var dayNavBar: LinearLayout? = null
    private var navCells: List<LinearLayout> = emptyList()
    private var navIcons: List<TextView> = emptyList()
    private var navLabels: List<TextView> = emptyList()
    private var showingNightScreen: Boolean? = null

    // Tracks active night screen variant so test countdown updates in-place and transitions cleanly at 23:00
    private var nightScreenMode: Int = NIGHT_MODE_NONE
    private var nightCountdownView: TextView? = null

    private var activeDialog: AlertDialog? = null
    private var page = 0
    private var busy = false
    private var density = 1f

    private var topInset = 0
    private var bottomInset = 0

    // Tracks consecutive taps on the hidden Device Owner exit trigger
    private var ownerExitTapCount = 0
    private var ownerExitLastTapMs = 0L

    private val regularTypeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val boldTypeface by lazy { Typeface.create("sans-serif-medium", Typeface.BOLD) }

    private val refreshTick = Runnable {
        if (!isUiActive()) return@Runnable
        val snap = controller.snapshot(persistClock = false)
        val testExpired = snap.testLockEndSeconds > 0L && snap.nowSeconds >= snap.testLockEndSeconds
        val kioskChanged = (showingNightScreen == true) != controller.isKioskActive(snap)
        if (testExpired || kioskChanged) {
            GuardRuntime.policyExecutor.execute {
                val reconciled = runCatching { controller.reconcile("ui-refresh") }
                    .getOrNull() ?: return@execute
                GuardRuntime.mainHandler.post {
                    if (!isUiActive()) return@post
                    render(reconciled)
                    applyLockTaskState(reconciled)
                    scheduleForegroundRefresh(reconciled)
                }
            }
        } else {
            render(snap)
            applyLockTaskState(snap)
            scheduleForegroundRefresh(snap)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        controller = GuardRuntime.coordinator(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        createNotificationChannel()
        render()
        if (savedInstanceState == null && showingNightScreen != true) {
            requestNotificationPermissionIfNeeded()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::controller.isInitialized) return
        val fastSnapshot = controller.snapshot(persistClock = false)
        render(fastSnapshot)
        applyLockTaskState(fastSnapshot)
        scheduleForegroundRefresh(fastSnapshot)

        GuardRuntime.policyExecutor.execute {
            val reconciled = runCatching { controller.reconcile("activity-resume") }
                .getOrNull() ?: return@execute
            GuardRuntime.mainHandler.post {
                if (!isUiActive()) return@post
                render(reconciled)
                applyLockTaskState(reconciled)
                scheduleForegroundRefresh(reconciled)
            }
        }

        if (GuardRuntime.isUserUnlocked(this)) {
            GuardRuntime.networkExecutor.execute {
                val updated = runCatching { PrayerClock.refreshFromAviny(controller.store) }
                    .getOrDefault(false)
                if (updated) {
                    GuardRuntime.mainHandler.post {
                        if (isUiActive()) {
                            render()
                            scheduleForegroundRefresh()
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
    }

    override fun onDestroy() {
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if ((requestCode == REQ_SEND_SMS || requestCode == REQ_POST_NOTIFICATIONS) && isUiActive()) {
            render()
        }
    }

    // Registers the notification channel before any runtime permission request or notification post
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "وضعیت محافظ خواب شب",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "اعلان فعال بودن قفل شبانه و وضعیت سرویس پس‌زمینه"
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun isNotificationPermissionGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isNotificationPermissionGranted() &&
            GuardRuntime.isUserUnlocked(this)
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    private fun isUiActive(): Boolean = !isFinishing && !isDestroyed

    private fun applyLockTaskState(snapshot: GuardSnapshot) {
        if (controller.isDeviceOwner && controller.isKioskActive(snapshot)) {
            runCatching { startLockTask() }
        } else {
            runCatching { stopLockTask() }
        }
    }

    private fun scheduleForegroundRefresh(snapshot: GuardSnapshot = controller.snapshot(persistClock = false)) {
        GuardRuntime.mainHandler.removeCallbacks(refreshTick)
        val delayMs = PolicyScheduler.nextUiRefreshDelayMillis(snapshot, controller.store)
        GuardRuntime.mainHandler.postDelayed(refreshTick, delayMs)
    }

    private fun configureSystemBars(lightIcons: Boolean, statusColor: Int, navColor: Int) {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (lightIcons) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (lightIcons) {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                0
            }
        }
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = statusColor
            @Suppress("DEPRECATION")
            window.navigationBarColor = navColor
        }
    }

    private fun attachInsets(target: View, onUpdate: () -> Unit) {
        target.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            if (top != topInset || bottom != bottomInset) {
                topInset = top
                bottomInset = bottom
                onUpdate()
            }
            insets
        }
        target.requestApplyInsets()
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun shape(color: Int, radius: Int = 18, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            stroke?.let { setStroke(dp(1), it) }
        }

    private fun text(label: String, size: Float, color: Int = INK, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
            includeFontPadding = true
            setLineSpacing(dp(3).toFloat(), 1.02f)
            typeface = if (bold) boldTypeface else regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

    private fun vertical(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun card(
        parent: LinearLayout = root,
        fill: Int = Color.WHITE,
        radius: Int = 22,
        padding: Int = 18,
        block: LinearLayout.() -> Unit
    ) {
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
        text(label, 11f, if (good) GREEN else AMBER, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = shape(if (good) GREEN_BG else AMBER_BG, 12)
        }

    private fun item(
        parent: LinearLayout,
        symbol: String,
        heading: String,
        detail: String,
        actionText: String,
        enabled: Boolean = true,
        callback: () -> Unit
    ) {
        val wrap = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(73)
        }
        val icon = text(symbol, 24f, BLUE, true).apply {
            gravity = Gravity.CENTER
            background = shape(PALE, 14)
        }
        wrap.addView(icon, LinearLayout.LayoutParams(dp(47), dp(47)).apply { marginEnd = dp(12) })
        val label = vertical()
        label.addView(text(heading, 15.5f, INK, true))
        label.addView(text(detail, 12.5f, MUTED))
        wrap.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        val act = text(actionText, 12f, if (enabled) BLUE else MUTED, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = shape(if (enabled) PALE else BG, 12)
        }
        wrap.addView(act)
        wrap.setOnClickListener { callback() }
        parent.addView(wrap)
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(
            View(this).apply { setBackgroundColor(LINE) },
            LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        )
    }

    private fun section(title: String, subtitle: String? = null) {
        root.addView(
            text(title, 18f, INK, true),
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(13)
                bottomMargin = dp(4)
            }
        )
        if (subtitle != null) {
            root.addView(
                text(subtitle, 12f, MUTED),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
            )
        }
    }

    private fun render(snapshot: GuardSnapshot = controller.snapshot(persistClock = false)) {
        if (controller.isKioskActive(snapshot)) {
            renderNight(snapshot)
            return
        }
        ensureDayShell()
        configureSystemBars(lightIcons = true, statusColor = BG, navColor = Color.WHITE)
        root.removeAllViews()
        header()
        when (page) {
            0 -> home(snapshot)
            1 -> protection(snapshot)
            2 -> permissions()
            3 -> progress()
        }
        updateNavSelection()
    }

    private fun ensureDayShell() {
        if (showingNightScreen == false && dayShell != null) return
        val outer = vertical().apply { setBackgroundColor(BG) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root = vertical()
        scroll.addView(root)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bar = buildBottomNav()
        outer.addView(bar, LinearLayout.LayoutParams(-1, -2))

        dayShell = outer
        dayScroll = scroll
        dayNavBar = bar
        showingNightScreen = false
        nightScreenMode = NIGHT_MODE_NONE
        nightCountdownView = null
        applyDayPadding()
        attachInsets(outer) { applyDayPadding() }
        setContentView(outer)
    }

    private fun applyDayPadding() {
        if (::root.isInitialized) {
            root.setPadding(dp(20), topInset + dp(17), dp(20), dp(24))
        }
        dayNavBar?.setPadding(dp(8), dp(8), dp(8), bottomInset + dp(8))
    }

    private fun buildBottomNav(): LinearLayout {
        val bar = row().apply { setBackgroundColor(Color.WHITE) }
        val labels = listOf("خانه", "محافظت", "دسترسی‌ها", "پیشرفت")
        val symbols = listOf("⌂", "♢", "⚙", "◉")
        val cells = ArrayList<LinearLayout>(4)
        val icons = ArrayList<TextView>(4)
        val texts = ArrayList<TextView>(4)

        for (i in 0..3) {
            val cell = vertical().apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            val iconView = text(symbols[i], 22f, MUTED, true).apply { gravity = Gravity.CENTER }
            val labelView = text(labels[i], 11.5f, MUTED, false).apply { gravity = Gravity.CENTER }
            cell.addView(iconView)
            cell.addView(labelView)
            cell.setOnClickListener {
                if (page != i) {
                    page = i
                    dayScroll?.scrollTo(0, 0)
                    render()
                }
            }
            bar.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(3) })
            cells.add(cell)
            icons.add(iconView)
            texts.add(labelView)
        }
        navCells = cells
        navIcons = icons
        navLabels = texts
        return bar
    }

    private fun updateNavSelection() {
        for (i in navCells.indices) {
            val selected = i == page
            navCells[i].background = shape(if (selected) PALE else Color.WHITE, 14)
            navIcons[i].setTextColor(if (selected) BLUE else MUTED)
            navLabels[i].setTextColor(if (selected) BLUE else MUTED)
            navLabels[i].typeface = if (selected) boldTypeface else regularTypeface
        }
    }

    private fun header() {
        val head = row()
        val brand = text("✦", 27f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = shape(BLUE, 15)
        }
        head.addView(brand, LinearLayout.LayoutParams(dp(51), dp(51)).apply { marginEnd = dp(12) })
        val names = vertical()
        names.addView(text("محافظ خواب شب", 23f, INK, true))
        names.addView(text("آرامش بیشتر، تمرکز بهتر", 12.5f, MUTED))
        head.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill(if (controller.store.armed) "فعال" else "آزمایشی", controller.store.armed))
        root.addView(head, LinearLayout.LayoutParams(-1, dp(61)).apply { bottomMargin = dp(23) })
    }

    private fun home(s: GuardSnapshot) {
        val gradient = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(36, 61, 117), Color.rgb(69, 104, 230))
        ).apply {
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
        hero.addView(
            text(
                if (controller.store.armed) "قفل شب هر شب به‌صورت خودکار اجرا می‌شود."
                else "برای فعال‌کردن محافظ، ابتدا دسترسی‌ها را بررسی کن.",
                13f,
                Color.rgb(224, 233, 255)
            )
        )
        space(hero, 15)
        val state = text(
            if (controller.isDeviceOwner) "حالت مدیریتی کامل: آماده"
            else "فعال‌سازی اولیه لازم است",
            12f,
            Color.WHITE,
            true
        ).apply {
            background = shape(Color.rgb(99, 129, 225), 12)
            setPadding(dp(13), dp(10), dp(13), dp(10))
        }
        hero.addView(state)
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(19) })

        if (s.clockSuspect) {
            card(fill = Color.rgb(255, 241, 233)) {
                addView(text("ساعت گوشی نیاز به بررسی دارد", 16f, Color.rgb(164, 76, 30), true))
                addView(text("ممکن است زمان قفل درست محاسبه نشود.", 13f, MUTED))
                if (s.has(NativePolicy.PRAYER_WINDOW)) {
                    item(this, "!", "تأیید ساعت", "با رمز فرد مورد اعتماد", "بررسی") {
                        reviewClockAlert()
                    }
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
            val sourceLabel = if (controller.store.prayerSource == PrayerClock.SOURCE_AVINY) {
                "اذان ظهر یزد (آنلاین)"
            } else {
                "اذان ظهر یزد (برآورد آفلاین)"
            }
            item(this, "◉", sourceLabel, timestamp(s.noonSeconds), "جزئیات") {
                alert("تنظیمات از ۳۰ دقیقه پیش از اذان ظهر تا ۳۰ دقیقه بعد از آن قابل تغییر هستند.")
            }
            divider(this)
            item(
                this,
                "▣",
                "برنامه‌های محدودشده",
                "${controller.store.selectedPackages.size} برنامه انتخاب شده",
                "مدیریت"
            ) {
                page = 1
                render()
            }
        }
        card(fill = PALE) {
            addView(text("دسترسی‌های لازم", 16f, INK, true))
            space(this, 6)
            addView(text("با یک لمس، مستقیم به تنظیمات اندروید برو.", 13f, MUTED))
            space(this, 10)
            buttonIn(this, "بررسی دسترسی‌ها", true) {
                page = 2
                render()
            }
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
            item(
                this,
                "⌛",
                "آزادی اضطراری",
                if (s.has(NativePolicy.GRACE_ACTIVE)) {
                    "فعال تا ${timestamp(controller.store.graceEndSeconds)}"
                } else {
                    "۴۸ ساعت با رمز فرد مورد اعتماد"
                },
                "رمز"
            ) {
                askRecovery()
            }
        }
        // Test timer card available outside real night without requiring noon edit window
        card {
            val testDetail = if (controller.isDeviceOwner) {
                "قفل فوری برنامه‌ها برای مدت دلخواه (۱ تا ۱۲۰ دقیقه)"
            } else {
                "شبیه‌سازی — بدون Device Owner"
            }
            item(this, "⏱", "آزمایش قفل (تایمر تست)", testDetail, "شروع") {
                showTestTimerDialog()
            }
        }
        section("برنامه‌ها و سایت‌ها")
        card {
            item(
                this,
                "▦",
                "برنامه‌های منتخب",
                "${controller.store.selectedPackages.size} مورد",
                "انتخاب"
            ) {
                chooseApps()
            }
            divider(this)
            item(
                this,
                "◎",
                "فیلتر سایت‌های بزرگسالان",
                if (controller.store.adultSiteFilter) "درخواست فیلتر روشن است" else "خاموش",
                "تنظیم"
            ) {
                changeSiteFilter()
            }
            divider(this)
            item(this, "✧", "رمز فرد مورد اعتماد", "تعریف یا تغییر رمز ثابت", "تنظیم") {
                configureTrustedCode()
            }
        }
        if (!controller.store.armed) {
            card(fill = PALE) {
                addView(text("شروع محافظت", 17f, INK, true))
                space(this, 5)
                addView(text("قبل از شروع، مجوزها و تماس اضطراری را آزمایش کن.", 13f, MUTED))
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
                addView(text("تغییر تنظیمات فعلاً بسته است", 14f, AMBER, true))
                space(this, 6)
                addView(
                    text(
                        "از نیم ساعت قبل تا نیم ساعت بعد از اذان ظهر می‌توانی قوانین را تغییر بدهی.",
                        12.5f,
                        MUTED
                    )
                )
            }
        }
    }

    private fun permissions() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val receiver = ComponentName(this, GuardAdminReceiver::class.java)
        val admin = dpm?.isAdminActive(receiver) == true
        val owner = dpm?.isDeviceOwnerApp(packageName) == true
        val exact = Build.VERSION.SDK_INT < 31 ||
            getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        val battery = getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
        val smsPermission = checkSelfPermission(Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
        val notifPermission = isNotificationPermissionGranted()

        section("دسترسی‌های برنامه", "روی هر مورد بزن تا صفحه مربوط در گوشی باز شود")
        card {
            item(
                this,
                "♢",
                "مدیر دستگاه (Device Admin)",
                if (admin) "فعال شده" else "برای دسترسی پایه مدیریتی",
                if (admin) "فعال ✓" else "فعال‌کردن"
            ) {
                if (admin) {
                    alert("مدیر دستگاه فعال است. برای حالت سخت‌گیرانه‌تر، Device Owner جداگانه لازم است.")
                } else {
                    requestDeviceAdmin()
                }
            }
            divider(this)
            item(
                this,
                "▣",
                "مدیریت کامل (Device Owner)",
                if (owner) "روی این دستگاه فعال است" else "به راه‌اندازی ویژه نیاز دارد",
                if (owner) "فعال ✓" else "راهنما"
            ) { explainOwner() }
            divider(this)
            item(
                this,
                "◷",
                "زمان‌بندی دقیق",
                if (exact) "مجوز فعال است" else "برای شروع دقیق قفل ساعت ۲۳",
                if (exact) "فعال ✓" else "اجازه"
            ) {
                if (exact) {
                    alert("مجوز زمان‌بندی دقیق فعال است.")
                } else {
                    safeStart(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            }
            divider(this)
            item(
                this,
                "⚡",
                "تنظیمات باتری",
                if (battery) "محدودیت پس‌زمینه برداشته شده" else "برای جلوگیری از بسته‌شدن برنامه",
                "بازکردن"
            ) { batterySettings() }
            divider(this)
            item(
                this,
                "✉",
                "اجازه ارسال پیامک",
                if (smsPermission) "فعال است" else "برای ارسال مستقیم پیامک",
                if (smsPermission) "فعال ✓" else "اجازه"
            ) {
                if (smsPermission) {
                    alert("اجازه ارسال پیامک فعال است.")
                } else {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
                }
            }
            divider(this)
            item(
                this,
                "◈",
                "اجازه اعلان‌ها",
                if (notifPermission) "فعال است" else "برای نمایش وضعیت قفل شبانه و سرویس پس‌زمینه",
                if (notifPermission) "فعال ✓" else "اجازه"
            ) {
                if (notifPermission) {
                    alert("اجازه اعلان‌ها فعال است.")
                } else {
                    requestNotificationPermission()
                }
            }
            divider(this)
            item(this, "⚙", "صفحه اطلاعات برنامه", "مجوزها، باتری و تنظیمات پیشرفته", "تنظیمات") {
                appInfo()
            }
        }
        card(fill = PALE) {
            addView(text("تفاوت دو حالت", 16f, INK, true))
            space(this, 6)
            addView(
                text(
                    "Device Admin با یک دکمه فعال می‌شود، اما جلوی همه روش‌های حذف را نمی‌گیرد. برای محافظت قوی‌تر باید گوشی جداگانه در حالت Device Owner راه‌اندازی شود.",
                    13.5f,
                    MUTED
                )
            )
            // Hidden 7-tap trigger for direct Device Owner exit behind trusted password
            setOnClickListener { handleSecretOwnerExitTap() }
        }
    }

    private fun progress() {
        section("پیشرفت من", "هر روز، یک قدم رو به جلو")
        val unlocked = GuardRuntime.isUserUnlocked(this)
        val p = if (unlocked) getSharedPreferences("habit", MODE_PRIVATE) else null
        val start = p?.getLong("start", System.currentTimeMillis()) ?: System.currentTimeMillis()
        if (p != null && !p.contains("start")) p.edit().putLong("start", start).apply()
        val days = Duration.ofMillis(System.currentTimeMillis() - start).toDays().coerceAtLeast(0)
        card(fill = PALE) {
            addView(text("$days", 48f, BLUE, true).apply { gravity = Gravity.CENTER })
            addView(text("روز از شروع مسیر", 17f, INK, true).apply { gravity = Gravity.CENTER })
            space(this, 12)
            addView(text("این عدد برای کمک به پیگیری عادته، نه قضاوت‌کردن درباره خودت.", 13f, MUTED))
        }
        if (p != null) {
            card {
                item(this, "↻", "شروع دوباره شمارنده", "با تأیید خودت", "شروع") {
                    showDialog(
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("شروع دوباره")
                            .setMessage("شمارنده از امروز دوباره شروع شود؟")
                            .setNegativeButton("انصراف", null)
                            .setPositiveButton("بله") { _, _ ->
                                p.edit().putLong("start", System.currentTimeMillis()).apply()
                                render()
                            }
                    )
                }
            }
        }
        card {
            item(this, "+", "کمک فوری", "آزادی ۴۸ ساعته با رمز ثابت", "ورود رمز") { askRecovery() }
        }
    }

    private fun renderNight(snapshot: GuardSnapshot) {
        configureSystemBars(lightIcons = false, statusColor = Color.BLACK, navColor = Color.BLACK)
        val realNight = controller.isRealNightActive(snapshot)
        val testOnly = snapshot.has(NativePolicy.TEST_LOCK) && !realNight
        val simulated = testOnly && !controller.isDeviceOwner
        val targetMode = when {
            realNight -> NIGHT_MODE_REAL
            simulated -> NIGHT_MODE_TEST_SIMULATED
            else -> NIGHT_MODE_TEST_OWNER
        }

        if (showingNightScreen == true && nightScreenMode == targetMode) {
            if (testOnly) {
                nightCountdownView?.text = formatTestCountdown(snapshot)
            }
            return
        }

        val outer = vertical().apply { setBackgroundColor(Color.BLACK) }
        fun applyNightPadding() {
            outer.setPadding(dp(27), topInset + dp(35), dp(27), bottomInset + dp(35))
        }
        applyNightPadding()
        attachInsets(outer) { applyNightPadding() }

        if (simulated) {
            val simBadge = text(
                "شبیه‌سازی — بدون Device Owner",
                12f,
                Color.rgb(255, 209, 138),
                true
            ).apply {
                gravity = Gravity.CENTER
                background = shape(Color.rgb(58, 39, 16), 12)
                setPadding(dp(12), dp(7), dp(12), dp(7))
            }
            outer.addView(simBadge, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            })
        }

        val top = text("☾", 72f, Color.rgb(119, 154, 231), true).apply { gravity = Gravity.CENTER }
        outer.addView(top, LinearLayout.LayoutParams(-1, 0, 1.2f))

        val titleLabel = if (testOnly) "تایمر تست قفل" else "وقت استراحت است"
        outer.addView(
            text(titleLabel, 28f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        )
        space(outer, 10)

        val subtitleView = text(
            if (testOnly) formatTestCountdown(snapshot) else "گوشی تا ساعت ۰۵:۰۰ محدود می‌ماند.",
            15f,
            Color.rgb(174, 187, 206)
        ).apply {
            gravity = Gravity.CENTER
        }
        outer.addView(subtitleView)
        nightCountdownView = if (testOnly) subtitleView else null

        space(outer, 18)
        nightButton(outer, "☎   تماس ضروری") { dial() }
        nightButton(outer, "✉   ارسال پیامک") { sms() }
        nightButton(outer, "◷   آلارم") { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) }
        if (realNight) {
            nightButton(outer, "⌁   رمز فرد مورد اعتماد") { askRecovery() }
        }
        // Show early exit button ONLY when TEST_LOCK is active and real night kiosk is NOT active
        if (testOnly) {
            val exitLabel = if (simulated) "✕   پایان پیش‌نمایش" else "✕   پایان تست"
            nightButton(outer, exitLabel, Color.rgb(56, 30, 38)) { confirmEarlyExitTest() }
        }
        space(outer, 28)
        outer.addView(
            text("تماس اضطراری اندروید همیشه باید در دسترس بماند.", 12f, Color.rgb(143, 157, 177))
                .apply { gravity = Gravity.CENTER }
        )
        outer.addView(View(this), LinearLayout.LayoutParams(1, 0, 0.6f))
        dayShell = null
        showingNightScreen = true
        nightScreenMode = targetMode
        setContentView(outer)
    }

    private fun formatTestCountdown(snapshot: GuardSnapshot): String {
        val remaining = (snapshot.testLockEndSeconds - snapshot.nowSeconds).coerceAtLeast(0L)
        val remainingText = when {
            remaining <= 0L -> "در حال آزادسازی..."
            remaining < 60L -> "$remaining ثانیه باقی‌مانده"
            else -> "${(remaining + 59L) / 60L} دقیقه باقی‌مانده"
        }
        return "آزادسازی خودکار در ${clockTime(snapshot.testLockEndSeconds)} — $remainingText"
    }

    private fun showTestTimerDialog() {
        val current = controller.snapshot(persistClock = false)
        if (controller.isRealNightActive(current)) {
            alert("در زمان قفل واقعی شب (۲۳ تا ۰۵) امکان شروع تایمر تست وجود ندارد.")
            return
        }
        if (current.has(NativePolicy.TEST_LOCK)) {
            alert("یک تایمر تست هم‌اکنون فعال است.")
            return
        }

        val owner = controller.isDeviceOwner
        val container = vertical().apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        // Status banner distinguishing real Device Owner lock from simulation preview
        val bannerText = if (owner) {
            "حالت تست واقعی (Device Owner) — برنامه‌ها معلق می‌شوند و تا پایان تایمر در صفحه شب می‌مانید."
        } else {
            "شبیه‌سازی — بدون Device Owner: فقط صفحه شب و تایمر نمایش داده می‌شوند و برنامه‌های دیگر قفل نمی‌شوند."
        }
        val banner = text(bannerText, 12.5f, if (owner) GREEN else AMBER, true).apply {
            background = shape(if (owner) GREEN_BG else AMBER_BG, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        container.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        val input = textInput("یا مدت دلخواه (۱ تا ۱۲۰ دقیقه)").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("15")
            setSelection(text.length)
        }

        val presets = listOf(5L, 15L, 30L, 60L)
        val chipRow = row()
        val chips = ArrayList<TextView>(presets.size)

        fun updateChipSelection(selectedMinutes: Long?) {
            for (i in presets.indices) {
                val active = presets[i] == selectedMinutes
                chips[i].background = shape(if (active) BLUE else PALE, 12)
                chips[i].setTextColor(if (active) Color.WHITE else BLUE)
            }
        }

        for (i in presets.indices) {
            val minutes = presets[i]
            val chip = text("$minutes دقیقه", 12.5f, BLUE, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    input.setText(minutes.toString())
                    input.setSelection(input.text.length)
                    updateChipSelection(minutes)
                }
            }
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i < presets.lastIndex) marginEnd = dp(6)
                }
            )
            chips.add(chip)
        }
        updateChipSelection(15L)

        container.addView(chipRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        container.addView(input, LinearLayout.LayoutParams(-1, -2))

        showDialog(
            AlertDialog.Builder(this)
                .setTitle("تایمر تست قفل")
                .setView(container)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("شروع تست") { _, _ ->
                    val raw = normalizeDigits(input.text.toString().trim())
                    val minutes = raw.toLongOrNull()
                    if (minutes == null ||
                        minutes !in NativePolicy.MIN_TEST_DURATION_MINUTES..NativePolicy.MAX_TEST_DURATION_MINUTES
                    ) {
                        alert("لطفاً عددی بین ۱ تا ۱۲۰ دقیقه وارد کن.")
                        return@setPositiveButton
                    }
                    runPolicyTask(
                        work = { controller.startTestLock(minutes) },
                        onDone = { latest ->
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                        }
                    )
                }
        )
    }

    // Tiered early exit policy: free in simulation, confirmation if unarmed DO, password if armed DO
    private fun confirmEarlyExitTest() {
        val current = controller.snapshot(persistClock = false)
        if (controller.isRealNightActive(current) || !current.has(NativePolicy.TEST_LOCK)) {
            render(current)
            applyLockTaskState(current)
            scheduleForegroundRefresh(current)
            return
        }

        if (!controller.isDeviceOwner) {
            executeStopTestLock()
            return
        }

        if (!controller.store.armed) {
            showDialog(
                AlertDialog.Builder(this)
                    .setTitle("پایان زودهنگام تست")
                    .setMessage("تایمر تست متوقف شود و قفل آزمایشی برداشته شود؟")
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("بله، پایان تست") { _, _ ->
                        executeStopTestLock()
                    }
            )
            return
        }

        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن.")
            return
        }
        val code = textInput("رمز فرد مورد اعتماد", password = true)
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("پایان زودهنگام تست")
                .setMessage("چون حالت سخت‌گیرانه فعال است، خروج زودهنگام فقط با رمز فرد مورد اعتماد (بدون مصرف سهمیه آزادی ۴۸ ساعته) یا انتظار تا پایان تایمر ممکن است.")
                .setView(code)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید و پایان تست") { _, _ ->
                    val pw = code.text.toString().toCharArray()
                    code.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                val store = SecretStore(applicationContext)
                                when {
                                    !store.isConfigured() ->
                                        "رمز فرد مورد اعتماد تنظیم نشده است." to null
                                    store.isLockedOut() ->
                                        "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن." to null
                                    store.verify(pw) ->
                                        null to controller.stopTestLock()
                                    else ->
                                        "رمز اشتباه است." to null
                                }
                            } finally {
                                pw.fill('\u0000')
                            }
                        },
                        onDone = { (errorMsg, latest) ->
                            val resolved = latest ?: controller.snapshot(persistClock = false)
                            render(resolved)
                            applyLockTaskState(resolved)
                            scheduleForegroundRefresh(resolved)
                            if (errorMsg != null) alert(errorMsg)
                        }
                    )
                }
        )
    }

    private fun executeStopTestLock() {
        runPolicyTask(
            work = { controller.stopTestLock() },
            onDone = { latest ->
                render(latest)
                applyLockTaskState(latest)
                scheduleForegroundRefresh(latest)
            }
        )
    }

    private fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
                else -> append(ch)
            }
        }
    }

    private fun nightButton(
        parent: LinearLayout,
        label: String,
        fillColor: Int = Color.rgb(25, 34, 52),
        callback: () -> Unit
    ) {
        val b = text(label, 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = shape(fillColor, 16)
            setPadding(dp(16), dp(17), dp(16), dp(17))
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun buttonIn(parent: LinearLayout, label: String, primary: Boolean, callback: () -> Unit) {
        val b = text(label, 14f, if (primary) Color.WHITE else BLUE, true).apply {
            gravity = Gravity.CENTER
            background = shape(if (primary) BLUE else PALE, 14)
            setPadding(dp(15), dp(14), dp(15), dp(14))
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2))
    }

    private fun requestDeviceAdmin() {
        val admin = ComponentName(this, GuardAdminReceiver::class.java)
        safeStart(
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "برای قفل‌کردن صفحه و استفاده از امکانات مدیریتی، این دسترسی را فعال کن. این مجوز با Device Owner فرق دارد."
                )
            }
        )
    }

    private fun explainOwner() {
        alert("حالت Device Owner را نمی‌شود مثل یک مجوز معمولی از داخل تنظیمات فعال کرد. این حالت هنگام راه‌اندازی ویژه یا پس از بازنشانی دستگاه تنظیم می‌شود. قبل از بازنشانی، از اطلاعات گوشی بکاپ بگیر و تماس اضطراری و بازیابی را آزمایش کن.")
    }

    // Detects 7 rapid taps on the permissions info card to unlock direct Device Owner removal
    private fun handleSecretOwnerExitTap() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            ownerExitTapCount = 0
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - ownerExitLastTapMs > SECRET_EXIT_TAP_WINDOW_MS) {
            ownerExitTapCount = 1
        } else {
            ownerExitTapCount++
        }
        ownerExitLastTapMs = now
        if (ownerExitTapCount >= SECRET_EXIT_REQUIRED_TAPS) {
            ownerExitTapCount = 0
            confirmSecretClearDeviceOwner()
        }
    }

    // Password-protected direct escape hatch calling clearDeviceOwnerApp without factory reset
    private fun confirmSecretClearDeviceOwner() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm?.isDeviceOwnerApp(packageName) != true) {
            alert("این برنامه در حالت Device Owner نیست.")
            return
        }
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن.")
            return
        }
        val secretStore = SecretStore(applicationContext)
        if (secretStore.isConfigured()) {
            val code = textInput("رمز فرد مورد اعتماد", password = true)
            showDialog(
                AlertDialog.Builder(this)
                    .setTitle("خروج اضطراری از Device Owner")
                    .setMessage("این اقدام بدون نیاز به فکتوری‌ریست، وضعیت Device Owner را مستقیماً لغو می‌کند. رمز فرد مورد اعتماد را وارد کن.")
                    .setView(code)
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("لغو Device Owner") { _, _ ->
                        val pw = code.text.toString().toCharArray()
                        code.text.clear()
                        runCatching { stopLockTask() }
                        runPolicyTask(
                            work = {
                                try {
                                    val store = SecretStore(applicationContext)
                                    when {
                                        store.isLockedOut() ->
                                            "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن."
                                        store.verify(pw) -> clearDeviceOwnerDirectly(dpm)
                                        else -> "رمز اشتباه است."
                                    }
                                } finally {
                                    pw.fill('\u0000')
                                }
                            },
                            onDone = { msg ->
                                val latest = controller.snapshot(persistClock = false)
                                render(latest)
                                applyLockTaskState(latest)
                                scheduleForegroundRefresh(latest)
                                alert(msg)
                            }
                        )
                    }
            )
        } else if (!controller.store.armed) {
            // Fallback confirmation when Device Owner was provisioned before setting a trusted password
            val confirmInput = textInput("عبارت «خروج» را وارد کن")
            showDialog(
                AlertDialog.Builder(this)
                    .setTitle("خروج اضطراری از Device Owner")
                    .setMessage("هنوز رمز فرد مورد اعتماد تعریف نشده است. برای لغو مستقیم Device Owner بدون فکتوری‌ریست، عبارت «خروج» را بنویس.")
                    .setView(confirmInput)
                    .setNegativeButton("انصراف", null)
                    .setPositiveButton("لغو Device Owner") { _, _ ->
                        val typed = confirmInput.text.toString().trim()
                        confirmInput.text.clear()
                        if (typed != "خروج") {
                            alert("عبارت تأیید نادرست است.")
                            return@setPositiveButton
                        }
                        runCatching { stopLockTask() }
                        runPolicyTask(
                            work = { clearDeviceOwnerDirectly(dpm) },
                            onDone = { msg ->
                                val latest = controller.snapshot(persistClock = false)
                                render(latest)
                                applyLockTaskState(latest)
                                scheduleForegroundRefresh(latest)
                                alert(msg)
                            }
                        )
                    }
            )
        } else {
            alert("رمز فرد مورد اعتماد تنظیم نشده است.")
        }
    }

    private fun clearDeviceOwnerDirectly(dpm: DevicePolicyManager): String {
        if (!dpm.isDeviceOwnerApp(packageName)) {
            return "این برنامه در حالت Device Owner نیست."
        }
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(packageName)
        return if (!dpm.isDeviceOwnerApp(packageName)) {
            runCatching {
                controller.store.armed = false
                controller.store.clearTestLock()
                controller.store.testPoliciesApplied = false
                PolicyScheduler.cancel(applicationContext)
            }
            "حالت Device Owner با موفقیت لغو شد. اکنون می‌توانید برنامه را بدون فکتوری‌ریست مدیریت یا حذف کنید."
        } else {
            "لغو حالت Device Owner در این دستگاه تأیید نشد."
        }
    }

    private fun batterySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure { appInfo() }
    }

    private fun appInfo() {
        safeStart(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun textInput(hint: String, password: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            isSingleLine = true
        }

    private fun <T> runPolicyTask(work: () -> T, onDone: (T) -> Unit) {
        if (busy) return
        busy = true
        GuardRuntime.policyExecutor.execute {
            val outcome = runCatching(work)
            GuardRuntime.mainHandler.post {
                busy = false
                if (!isUiActive()) return@post
                outcome.onSuccess(onDone)
                    .onFailure { alert(it.message ?: "خطا در اجرای عملیات") }
            }
        }
    }

    private fun reviewClockAlert() {
        val s = controller.snapshot(persistClock = false)
        if (!s.has(NativePolicy.PRAYER_WINDOW) || s.has(NativePolicy.NIGHT)) {
            alert("بررسی ساعت فقط در پنجره ظهر انجام می‌شود.")
            return
        }
        val code = textInput("رمز فرد مورد اعتماد", password = true)
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("بررسی هشدار زمان")
                .setMessage("اول مطمئن شو تاریخ و ساعت خودکار دستگاه صحیح است. این اقدام با رمز فرد مورد اعتماد انجام می‌شود.")
                .setView(code)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید") { _, _ ->
                    val pw = code.text.toString().toCharArray()
                    code.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                val store = SecretStore(applicationContext)
                                when {
                                    store.isLockedOut() -> "تلاش‌های ناموفق زیاد بوده است؛ یک ساعت دیگر امتحان کن."
                                    store.verify(pw) -> {
                                        controller.store.clearClockAlert()
                                        controller.reconcile("clock-reverified", forceApply = true)
                                        null
                                    }
                                    else -> "رمز اشتباه است."
                                }
                            } finally {
                                pw.fill('\u0000')
                            }
                        },
                        onDone = { errorMsg ->
                            render()
                            if (errorMsg != null) alert(errorMsg)
                        }
                    )
                }
        )
    }

    private fun askRecovery() {
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("ابتدا قفل اولیه اندروید را باز کن. تماس اضطراری همچنان در دسترس است.")
            return
        }
        val code = textInput("رمز ثابت فرد مورد اعتماد", password = true)
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("فعال‌سازی آزادی ۴۸ ساعته")
                .setMessage("رمز را فقط یک بار برای این دوره می‌توان استفاده کرد. حذف برنامه آزاد نمی‌شود.")
                .setView(code)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("تأیید") { _, _ ->
                    val pwd = code.text.toString().toCharArray()
                    code.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                controller.redeemTrustedCode(pwd)
                            } finally {
                                pwd.fill('\u0000')
                            }
                        },
                        onDone = { message ->
                            val latest = controller.snapshot(persistClock = false)
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                            alert(message)
                        }
                    )
                }
        )
    }

    private fun configureTrustedCode() {
        if (!controller.canEdit()) {
            alert("تغییر رمز فقط در پنجره ظهر مجاز است.")
            return
        }
        if (!GuardRuntime.isUserUnlocked(this)) {
            alert("بعد از بازکردن قفل اولیه دستگاه تلاش کن.")
            return
        }
        val input = textInput("رمز ثابت (حداقل ۱۲ کاراکتر)", password = true)
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("تعریف رمز فرد مورد اعتماد")
                .setMessage("رمز را با یک کانال امن به فرد مورد اعتماد بسپار. رمز خام ذخیره نمی‌شود.")
                .setView(input)
                .setNegativeButton("انصراف", null)
                .setPositiveButton("ثبت") { _, _ ->
                    val data = input.text.toString().toCharArray()
                    input.text.clear()
                    runPolicyTask(
                        work = {
                            try {
                                SecretStore(applicationContext).configure(data)
                                "رمز به‌صورت هش مشتق‌شده ذخیره شد؛ متن اصلی رمز ذخیره نشده است."
                            } finally {
                                data.fill('\u0000')
                            }
                        },
                        onDone = { msg -> alert(msg) }
                    )
                }
        )
    }

    private fun chooseApps() {
        if (!controller.canEdit()) {
            alert("این تنظیم فقط در ظهر قابل تغییر است.")
            return
        }
        runPolicyTask(
            work = { controller.listUserLaunchableApps() },
            onDone = { found ->
                if (found.isEmpty()) {
                    alert("برنامه شخص ثالثی پیدا نشد.")
                    return@runPolicyTask
                }
                val selectedNow = controller.store.selectedPackages
                val labels = found.map { "${it.label} (${it.packageName})" }.toTypedArray()
                val choices = BooleanArray(found.size) { found[it].packageName in selectedNow }
                showDialog(
                    AlertDialog.Builder(this)
                        .setTitle("برنامه‌های محدودشده در روز")
                        .setMultiChoiceItems(labels, choices) { _, index, checked ->
                            choices[index] = checked
                        }
                        .setNegativeButton("انصراف", null)
                        .setPositiveButton("ذخیره") { _, _ ->
                            val picked = found.filterIndexed { i, _ -> choices[i] }
                                .map { it.packageName }
                                .toSet()
                            runPolicyTask(
                                work = {
                                    controller.store.selectedPackages = picked
                                    controller.reconcile("selected-apps")
                                },
                                onDone = { latest -> render(latest) }
                            )
                        }
                )
            }
        )
    }

    private fun changeSiteFilter() {
        if (!controller.canEdit()) {
            alert("فقط در پنجره ظهر قابل تغییر است.")
            return
        }
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("فیلتر سایت‌ها با Private DNS")
                .setMessage("این گزینه از Cloudflare Families استفاده می‌کند، نه فهرست سفارشی سایت‌ها. ممکن است روی بعضی شبکه‌ها DNS کار نکند و اتصال اینترنت مختل شود. فیلتر کامل و غیرقابل دورزدن نیست.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton(if (controller.store.adultSiteFilter) "خاموش کن" else "روشن کن") { _, _ ->
                    if (!controller.isDeviceOwner) {
                        alert("این فیلتر در نسخه اولیه به Device Owner نیاز دارد.")
                    } else {
                        runPolicyTask(
                            work = {
                                controller.store.adultSiteFilter = !controller.store.adultSiteFilter
                                controller.reconcile("dns-setting")
                            },
                            onDone = { latest ->
                                render(latest)
                                alert("درخواست تغییر DNS ثبت شد. وضعیت اعمال را بعد از اتصال شبکه بررسی کن.")
                            }
                        )
                    }
                }
        )
    }

    private fun confirmArm() {
        if (!controller.isDeviceOwner) {
            alert("برای سخت‌گیری واقعی باید گوشی در حالت Device Owner راه‌اندازی شود. نصب APK معمولی کافی نیست.")
            return
        }
        if (!GuardRuntime.isUserUnlocked(this) || !SecretStore(applicationContext).isConfigured()) {
            alert("ابتدا رمز فرد مورد اعتماد را تعریف کن.")
            return
        }
        val alarm = getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && alarm?.canScheduleExactAlarms() != true) {
            alert("برای اجرای دقیق ساعت ۲۳، مجوز زمان‌بندی دقیق لازم است.")
            return
        }
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("تأیید فعال‌سازی حالت سخت‌گیرانه")
                .setMessage("فقط پس از گرفتن بکاپ، آزمایش تماس اضطراری و داشتن روش بازیابی مستقل ادامه بده. قفل خواب می‌تواند دسترسی را مختل کند؛ حذف کامل Device Owner ممکن است به راه‌اندازی مجدد دستگاه نیاز داشته باشد.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("فعال کن") { _, _ ->
                    runPolicyTask(
                        work = {
                            controller.store.armed = true
                            controller.reconcile("manual-arm", forceApply = true)
                        },
                        onDone = { latest ->
                            render(latest)
                            applyLockTaskState(latest)
                            scheduleForegroundRefresh(latest)
                        }
                    )
                }
        )
    }

    private fun confirmRemoval() {
        if (!controller.snapshot(persistClock = false).has(NativePolicy.SETTINGS_ALLOWED)) {
            alert("حذف کامل فقط در پنجره ظهر مجاز است.")
            return
        }
        showDialog(
            AlertDialog.Builder(this)
                .setTitle("خروج از مدیریت دستگاه و حذف برنامه")
                .setMessage("این مسیر در Android 16 آزمایشی است. آزادکردن Device Owner ممکن است موفق نشود و سیاست‌هایی در سیستم باقی بمانند. در صورت شکست، از روش بازیابی دستگاه کمک بگیر.")
                .setNegativeButton("انصراف", null)
                .setPositiveButton("شروع خروج") { _, _ ->
                    runCatching { stopLockTask() }
                    runPolicyTask(
                        work = { controller.requestCompleteRemoval() },
                        onDone = { removed ->
                            if (removed) {
                                safeStart(
                                    Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))
                                )
                            } else {
                                alert("خروج کامل در این رام تأیید نشد. برنامه را بی‌اجازه حذف نکردیم.")
                            }
                            render()
                        }
                    )
                }
        )
    }

    private fun dial() {
        val input = textInput("شماره تماس (یا خالی برای شماره‌گیر)")
        input.inputType = InputType.TYPE_CLASS_PHONE
        showDialog(
            AlertDialog.Builder(this)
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
                }
        )
    }

    private fun sms() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        val number = textInput("شماره گیرنده").apply {
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val message = textInput("متن پیامک").apply {
            isSingleLine = false
            minLines = 3
        }
        panel.addView(number)
        panel.addView(message)
        showDialog(
            AlertDialog.Builder(this)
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
                        requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SEND_SMS)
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
                }
        )
    }

    private fun timestamp(seconds: Long): String {
        if (seconds <= 0L) return "نامشخص"
        return TIMESTAMP_FORMATTER.format(Instant.ofEpochSecond(seconds))
    }

    private fun clockTime(seconds: Long): String {
        if (seconds <= 0L) return "نامشخص"
        return CLOCK_FORMATTER.format(Instant.ofEpochSecond(seconds))
    }

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            alert("بازکردن این قابلیت در حالت فعلی مجاز یا ممکن نیست: ${e.message}")
        }
    }

    private fun showDialog(builder: AlertDialog.Builder) {
        if (!isUiActive()) return
        activeDialog?.dismiss()
        activeDialog = builder.create().also { it.show() }
    }

    private fun alert(message: String) {
        showDialog(AlertDialog.Builder(this).setMessage(message).setPositiveButton("باشه", null))
    }

    companion object {
        private const val REQ_SEND_SMS = 21
        private const val REQ_POST_NOTIFICATIONS = 22
        private const val NOTIFICATION_CHANNEL_ID = "night_sleep_guard_channel"
        private const val SECRET_EXIT_REQUIRED_TAPS = 7
        private const val SECRET_EXIT_TAP_WINDOW_MS = 3000L

        private const val NIGHT_MODE_NONE = 0
        private const val NIGHT_MODE_REAL = 1
        private const val NIGHT_MODE_TEST_OWNER = 2
        private const val NIGHT_MODE_TEST_SIMULATED = 3

        private val INK = Color.rgb(25, 36, 56)
        private val MUTED = Color.rgb(116, 129, 148)
        private val BLUE = Color.rgb(61, 101, 237)
        private val BG = Color.rgb(246, 248, 253)
        private val PALE = Color.rgb(234, 240, 255)
        private val LINE = Color.rgb(234, 238, 245)
        private val GREEN = Color.rgb(22, 158, 119)
        private val GREEN_BG = Color.rgb(230, 249, 241)
        private val AMBER = Color.rgb(167, 106, 40)
        private val AMBER_BG = Color.rgb(255, 244, 227)

        private val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)

        private val CLOCK_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)
    }
}
