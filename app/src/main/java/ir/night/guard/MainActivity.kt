package ir.night.guard

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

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
    private var isLowRamDevice = false

    private var topInset = 0
    private var bottomInset = 0

    // Tracks consecutive taps on the hidden Device Owner exit trigger
    private var ownerExitTapCount = 0
    private var ownerExitLastTapMs = 0L

    private val regularTypeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val boldTypeface by lazy { Typeface.create("sans-serif-medium", Typeface.BOLD) }

    private val p: Palette
        get() = Palette.current

    // Keep night-screen dialogs dark even if day theme is set to light
    private fun dialogPalette(): Palette =
        if (showingNightScreen == true) Palette.DarkPalette else Palette.current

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
        isLowRamDevice = getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        controller = GuardRuntime.coordinator(this)
        Palette.current = if (controller.store.themeMode == GuardStore.THEME_LIGHT) {
            Palette.LightPalette
        } else {
            Palette.DarkPalette
        }

        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        window.decorView.isForceDarkAllowed = false
        window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        window.setBackgroundDrawable(appBackdrop(Palette.current))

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

    private fun dpf(value: Float): Float = value * density

    private fun strokePx(dpVal: Float = 0.75f): Int = maxOf(1, (dpVal * density).roundToInt())

    private fun appBackdrop(palette: Palette): Drawable = AppBackdropDrawable(palette)

    // Builds a Liquid Glass surface: translucent fill, 0.75dp hairline stroke, and optional 40dp top sheen
    private fun glass(
        radiusDp: Int = R_CARD,
        fill: Int = p.glassFill,
        stroke: Int = p.hairline,
        sheen: Boolean = true,
        sheenColor: Int = p.sheen,
        strokeDp: Float = 0.75f
    ): Drawable {
        val strokeWidth = strokePx(strokeDp)
        val radiusPx = dpf(radiusDp.toFloat())
        val base = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (stroke != Color.TRANSPARENT) {
                setStroke(strokeWidth, stroke)
            }
        }
        if (!sheen || sheenColor == Color.TRANSPARENT) return base

        val innerRadius = (radiusPx - strokeWidth).coerceAtLeast(0f)
        val sheenLayer = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(sheenColor, sheenColor and 0x00FFFFFF)
        ).apply {
            cornerRadii = floatArrayOf(
                innerRadius, innerRadius,
                innerRadius, innerRadius,
                0f, 0f,
                0f, 0f
            )
        }
        return LayerDrawable(arrayOf(base, sheenLayer)).apply {
            setLayerHeight(1, dp(SHEEN_HEIGHT_DP))
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            setLayerInset(1, strokeWidth, strokeWidth, strokeWidth, 0)
        }
    }

    // Neutral Liquid Glass gradient surface for the hero card
    private fun glassGradient(
        radiusDp: Int,
        startColor: Int,
        endColor: Int,
        stroke: Int = p.hairline,
        sheen: Boolean = true
    ): Drawable {
        val strokeWidth = strokePx(0.75f)
        val radiusPx = dpf(radiusDp.toFloat())
        val base = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = radiusPx
            setStroke(strokeWidth, stroke)
        }
        if (!sheen) return base

        val innerRadius = (radiusPx - strokeWidth).coerceAtLeast(0f)
        val sheenLayer = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(p.sheen, p.sheen and 0x00FFFFFF)
        ).apply {
            cornerRadii = floatArrayOf(
                innerRadius, innerRadius,
                innerRadius, innerRadius,
                0f, 0f,
                0f, 0f
            )
        }
        return LayerDrawable(arrayOf(base, sheenLayer)).apply {
            setLayerHeight(1, dp(SHEEN_HEIGHT_DP))
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            setLayerInset(1, strokeWidth, strokeWidth, strokeWidth, 0)
        }
    }

    // Spring scale feedback (0.97) respecting reduced-motion and low-RAM devices; always returns false
    private fun pressable(target: View): View {
        target.setOnTouchListener { v, event ->
            val animEnabled = !isLowRamDevice && ValueAnimator.areAnimatorsEnabled()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (animEnabled) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(0.97f)
                            .scaleY(0.97f)
                            .setDuration(90L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    if (animEnabled) {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(200L)
                            .setInterpolator(OvershootInterpolator(2f))
                            .start()
                    } else {
                        v.scaleX = 1f
                        v.scaleY = 1f
                    }
                }
            }
            false
        }
        return target
    }

    private fun text(label: String, size: Float, color: Int = p.ink, bold: Boolean = false): TextView =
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
        fill: Int = p.glassFill,
        stroke: Int = p.hairline,
        radius: Int = R_CARD,
        padding: Int = 20,
        block: LinearLayout.() -> Unit
    ) {
        val panel = vertical().apply {
            background = glass(radiusDp = radius, fill = fill, stroke = stroke, sheen = true)
            setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
            elevation = 0f
        }
        parent.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.block()
    }

    private fun space(target: LinearLayout, amount: Int) {
        target.addView(View(this), LinearLayout.LayoutParams(1, dp(amount)))
    }

    private fun pill(label: String, good: Boolean = true): TextView =
        text(label, 12f, if (good) p.green else p.amber, true).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = glass(
                radiusDp = R_PILL,
                fill = if (good) p.greenBg else p.amberBg,
                stroke = p.hairline,
                sheen = false
            )
            elevation = 0f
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
            minimumHeight = dp(68)
        }
        val icon = text(symbol, 22f, p.blueText, true).apply {
            gravity = Gravity.CENTER
            background = glass(
                radiusDp = R_INNER,
                fill = p.blueGlow,
                stroke = p.blueRim,
                sheen = false
            )
            elevation = 0f
        }
        wrap.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
        val label = vertical()
        label.addView(text(heading, 16f, p.ink, true))
        label.addView(text(detail, 13f, p.muted))
        wrap.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        val act = text(actionText, 12f, if (enabled) p.blueText else p.muted, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = glass(
                radiusDp = R_PILL,
                fill = if (enabled) p.blueGlow else p.disabled,
                stroke = if (enabled) p.blueRim else p.hairline,
                sheen = false
            )
            elevation = 0f
        }
        wrap.addView(act, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        wrap.setOnClickListener { callback() }
        pressable(wrap)
        parent.addView(wrap)
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(
            View(this).apply { setBackgroundColor(p.line) },
            LinearLayout.LayoutParams(-1, strokePx(0.75f)).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        )
    }

    private fun section(title: String, subtitle: String? = null) {
        root.addView(
            text(title, 18f, p.ink, true),
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(16)
                bottomMargin = dp(4)
            }
        )
        if (subtitle != null) {
            root.addView(
                text(subtitle, 12f, p.muted),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
            )
        }
    }

    private fun render(snapshot: GuardSnapshot = controller.snapshot(persistClock = false)) {
        if (controller.isKioskActive(snapshot)) {
            renderNight(snapshot)
            return
        }
        ensureDayShell()
        configureSystemBars(
            lightIcons = !p.isDark,
            statusColor = Color.TRANSPARENT,
            navColor = Color.TRANSPARENT
        )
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
        // Leave outer transparent so window appBackdrop() radial glows remain visible
        val outer = vertical()
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        root = vertical()
        scroll.addView(root)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bar = buildBottomNav()
        outer.addView(
            bar,
            LinearLayout.LayoutParams(-1, dp(NAV_BAR_HEIGHT_DP)).apply {
                marginStart = dp(20)
                marginEnd = dp(20)
                topMargin = dp(8)
                bottomMargin = bottomInset + dp(NAV_BAR_BOTTOM_MARGIN_DP)
            }
        )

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
            root.setPadding(
                dp(20),
                topInset + dp(16),
                dp(20),
                dp(NAV_BAR_HEIGHT_DP + NAV_BAR_BOTTOM_MARGIN_DP)
            )
        }
        dayNavBar?.let { bar ->
            val lp = bar.layoutParams as? LinearLayout.LayoutParams ?: return@let
            val desiredBottom = bottomInset + dp(NAV_BAR_BOTTOM_MARGIN_DP)
            if (lp.bottomMargin != desiredBottom) {
                lp.bottomMargin = desiredBottom
                bar.layoutParams = lp
            }
        }
    }

    private fun buildBottomNav(): LinearLayout {
        val bar = row().apply {
            background = glass(
                radiusDp = R_BAR,
                fill = p.glassBar,
                stroke = p.hairline,
                sheen = true
            )
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = 0f
        }
        val labels = listOf("خانه", "محافظت", "دسترسی‌ها", "پیشرفت")
        val symbols = listOf("⌂", "♢", "⚙", "◉")
        val cells = ArrayList<LinearLayout>(4)
        val icons = ArrayList<TextView>(4)
        val texts = ArrayList<TextView>(4)

        for (i in labels.indices) {
            val cell = vertical().apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(4))
                elevation = 0f
            }
            val iconView = text(symbols[i], 20f, p.muted, true).apply { gravity = Gravity.CENTER }
            val labelView = text(labels[i], 12f, p.muted, false).apply { gravity = Gravity.CENTER }
            cell.addView(iconView)
            cell.addView(labelView)
            cell.setOnClickListener {
                if (page != i) {
                    page = i
                    dayScroll?.scrollTo(0, 0)
                    render()
                }
            }
            pressable(cell)
            // Add spacing strictly between cells to keep capsule symmetry
            bar.addView(
                cell,
                LinearLayout.LayoutParams(0, -1, 1f).apply {
                    if (i < labels.lastIndex) marginEnd = dp(4)
                }
            )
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
            navCells[i].background = if (selected) {
                glass(
                    radiusDp = R_NAV_PILL,
                    fill = p.blueGlow,
                    stroke = p.blueRim,
                    sheen = false
                )
            } else {
                null
            }
            if (!selected) {
                navCells[i].setBackgroundColor(Color.TRANSPARENT)
            }
            navIcons[i].setTextColor(if (selected) p.blueText else p.muted)
            navLabels[i].setTextColor(if (selected) p.blueText else p.muted)
            navLabels[i].typeface = if (selected) boldTypeface else regularTypeface
        }
    }

    private fun header() {
        val head = row()
        val brand = text("✦", 26f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = glass(
                radiusDp = R_INNER,
                fill = p.blue,
                stroke = p.blueRim,
                sheen = true
            )
            elevation = 0f
        }
        head.addView(brand, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
        val names = vertical()
        names.addView(text("محافظ خواب شب", 24f, p.ink, true))
        names.addView(text("آرامش بیشتر، تمرکز بهتر", 12f, p.muted))
        head.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill(if (controller.store.armed) "فعال" else "آزمایشی", controller.store.armed))
        root.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })
    }

    private fun home(s: GuardSnapshot) {
        // Neutral Liquid Glass hero card with subtle gradient; accents live on icon and status pill
        val hero = vertical().apply {
            background = glassGradient(
                radiusDp = R_CARD,
                startColor = p.heroA,
                endColor = p.heroB,
                stroke = p.hairline,
                sheen = true
            )
            setPadding(dp(24), dp(24), dp(24), dp(24))
            elevation = 0f
        }
        hero.addView(text("☾  برنامه خواب", 16f, p.blueText, true))
        space(hero, 12)
        hero.addView(text("۲۳:۰۰   —   ۰۵:۰۰", 32f, p.ink, true))
        space(hero, 8)
        hero.addView(
            text(
                if (controller.store.armed) "قفل شب هر شب به‌صورت خودکار اجرا می‌شود."
                else "برای فعال‌کردن محافظ، ابتدا دسترسی‌ها را بررسی کن.",
                14f,
                p.heroSub
            )
        )
        space(hero, 16)
        val ownerReady = controller.isDeviceOwner
        val state = text(
            if (ownerReady) "حالت مدیریتی کامل: آماده"
            else "فعال‌سازی اولیه لازم است",
            12f,
            if (ownerReady) p.green else p.blueText,
            true
        ).apply {
            background = glass(
                radiusDp = R_PILL,
                fill = if (ownerReady) p.greenBg else p.heroStateFill,
                stroke = if (ownerReady) p.hairline else p.blueRim,
                sheen = false
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = 0f
        }
        hero.addView(state, LinearLayout.LayoutParams(-2, -2))
        root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        if (s.clockSuspect) {
            card(fill = p.warnFill, stroke = p.hairline) {
                addView(text("ساعت گوشی نیاز به بررسی دارد", 16f, p.warnTitle, true))
                space(this, 4)
                addView(text("ممکن است زمان قفل درست محاسبه نشود.", 13f, p.muted))
                if (s.has(NativePolicy.PRAYER_WINDOW)) {
                    space(this, 8)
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
                "اذان ظهر تهران (آنلاین)"
            } else {
                "اذان ظهر تهران (برآورد آفلاین)"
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
        card(fill = p.pale, stroke = p.blueRim) {
            addView(text("دسترسی‌های لازم", 16f, p.ink, true))
            space(this, 4)
            addView(text("با یک لمس، مستقیم به تنظیمات اندروید برو.", 13f, p.muted))
            space(this, 12)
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
            item(this, "☀", "پنجره تنظیمات", "نیم ساعت قبل و بعد از اذان ظهر تهران", "اطلاعات") {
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
        // Visual theme preference switch: always accessible in day mode without canEdit() restriction
        section("ظاهر برنامه", "تغییر تم روزانه؛ صفحه قفل شب همیشه مشکی خالص می‌ماند")
        card {
            val switchContainer = row().apply {
                background = glass(
                    radiusDp = R_INNER,
                    fill = p.glassInner,
                    stroke = p.hairline,
                    sheen = false
                )
                setPadding(dp(4), dp(4), dp(4), dp(4))
                elevation = 0f
            }
            val darkSelected = p.isDark
            val darkBtn = text("☾  تیره", 14f, if (darkSelected) Color.WHITE else p.muted, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = if (darkSelected) {
                    glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
                } else {
                    null
                }
                if (!darkSelected) setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { applyThemeMode(GuardStore.THEME_DARK) }
            }
            val lightBtn = text("☀  روشن", 14f, if (!darkSelected) Color.WHITE else p.muted, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = if (!darkSelected) {
                    glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
                } else {
                    null
                }
                if (darkSelected) setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { applyThemeMode(GuardStore.THEME_LIGHT) }
            }
            pressable(darkBtn)
            pressable(lightBtn)
            switchContainer.addView(darkBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
            switchContainer.addView(lightBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(switchContainer, LinearLayout.LayoutParams(-1, -2))
        }
        if (!controller.store.armed) {
            card(fill = p.pale, stroke = p.blueRim) {
                addView(text("شروع محافظت", 18f, p.ink, true))
                space(this, 4)
                addView(text("قبل از شروع، مجوزها و تماس اضطراری را آزمایش کن.", 13f, p.muted))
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
            card(fill = p.lockWarnFill, stroke = p.hairline) {
                addView(text("تغییر تنظیمات فعلاً بسته است", 14f, p.amber, true))
                space(this, 4)
                addView(
                    text(
                        "از نیم ساعت قبل تا نیم ساعت بعد از اذان ظهر می‌توانی قوانین را تغییر بدهی.",
                        13f,
                        p.muted
                    )
                )
            }
        }
    }

    // Persists selected theme, updates backdrop, and rebuilds day shell immediately
    private fun applyThemeMode(mode: String) {
        if (controller.store.themeMode == mode) return
        controller.store.themeMode = mode
        Palette.current = if (mode == GuardStore.THEME_LIGHT) {
            Palette.LightPalette
        } else {
            Palette.DarkPalette
        }
        window.setBackgroundDrawable(appBackdrop(Palette.current))
        dayShell = null
        showingNightScreen = null
        render()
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
        // Intentionally NO pressable() on this card to keep the 7-tap Device Owner exit trigger hidden
        card(fill = p.pale, stroke = p.blueRim) {
            addView(text("تفاوت دو حالت", 16f, p.ink, true))
            space(this, 8)
            addView(
                text(
                    "Device Admin با یک دکمه فعال می‌شود، اما جلوی همه روش‌های حذف را نمی‌گیرد. برای محافظت قوی‌تر باید گوشی جداگانه در حالت Device Owner راه‌اندازی شود.",
                    14f,
                    p.muted
                )
            )
            // Hidden 7-tap trigger for direct Device Owner exit behind trusted password
            setOnClickListener { handleSecretOwnerExitTap() }
        }
    }

    private fun progress() {
        section("پیشرفت من", "هر روز، یک قدم رو به جلو")
        val unlocked = GuardRuntime.isUserUnlocked(this)
        val pPrefs = if (unlocked) getSharedPreferences("habit", MODE_PRIVATE) else null
        val start = pPrefs?.getLong("start", System.currentTimeMillis()) ?: System.currentTimeMillis()
        if (pPrefs != null && !pPrefs.contains("start")) pPrefs.edit().putLong("start", start).apply()
        val days = Duration.ofMillis(System.currentTimeMillis() - start).toDays().coerceAtLeast(0)
        card(fill = p.pale, stroke = p.blueRim) {
            addView(text("$days", 44f, p.blueText, true).apply { gravity = Gravity.CENTER })
            addView(text("روز از شروع مسیر", 18f, p.ink, true).apply { gravity = Gravity.CENTER })
            space(this, 12)
            addView(text("این عدد برای کمک به پیگیری عادته، نه قضاوت‌کردن درباره خودت.", 13f, p.muted))
        }
        if (pPrefs != null) {
            card {
                item(this, "↻", "شروع دوباره شمارنده", "با تأیید خودت", "شروع") {
                    showDialog(
                        dialogBuilder()
                            .setTitle("شروع دوباره")
                            .setMessage("شمارنده از امروز دوباره شروع شود؟")
                            .setNegativeButton("انصراف", null)
                            .setPositiveButton("بله") { _, _ ->
                                pPrefs.edit().putLong("start", System.currentTimeMillis()).apply()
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
        // Always pure OLED black regardless of selected day theme; no blobs, no animations, no blur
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
            outer.setPadding(dp(24), topInset + dp(32), dp(24), bottomInset + dp(32))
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
                background = glass(
                    radiusDp = R_PILL,
                    fill = Color.argb(0x33, 245, 181, 92),
                    stroke = Color.argb(0x38, 255, 209, 138),
                    sheen = false
                )
                setPadding(dp(12), dp(8), dp(12), dp(8))
                elevation = 0f
            }
            outer.addView(simBadge, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            })
        }

        val top = text("☾", 72f, Color.rgb(124, 155, 255), true).apply { gravity = Gravity.CENTER }
        outer.addView(top, LinearLayout.LayoutParams(-1, 0, 1.2f))

        val titleLabel = if (testOnly) "تایمر تست قفل" else "وقت استراحت است"
        outer.addView(
            text(titleLabel, 32f, Color.rgb(236, 241, 250), true).apply { gravity = Gravity.CENTER }
        )
        space(outer, 12)

        val subtitleView = text(
            if (testOnly) formatTestCountdown(snapshot) else "گوشی تا ساعت ۰۵:۰۰ محدود می‌ماند.",
            15f,
            Color.rgb(143, 157, 177)
        ).apply {
            gravity = Gravity.CENTER
        }
        outer.addView(subtitleView)
        nightCountdownView = if (testOnly) subtitleView else null

        space(outer, 20)
        nightButton(outer, "☎   تماس ضروری") { dial() }
        nightButton(outer, "✉   ارسال پیامک") { sms() }
        nightButton(outer, "◷   آلارم") { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) }
        if (realNight) {
            nightButton(outer, "⌁   رمز فرد مورد اعتماد") { askRecovery() }
        }
        // Show early exit button ONLY when TEST_LOCK is active and real night kiosk is NOT active
        if (testOnly) {
            val exitLabel = if (simulated) "✕   پایان پیش‌نمایش" else "✕   پایان تست"
            nightButton(
                outer,
                exitLabel,
                fillColor = Color.argb(0x36, 190, 56, 82),
                strokeColor = Color.argb(0x40, 240, 120, 140)
            ) { confirmEarlyExitTest() }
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

        val dpPal = dialogPalette()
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
        val banner = text(bannerText, 13f, if (owner) dpPal.green else dpPal.amber, true).apply {
            background = glass(
                radiusDp = R_INNER,
                fill = if (owner) dpPal.greenBg else dpPal.amberBg,
                stroke = dpPal.hairline,
                sheen = false
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = 0f
        }
        container.addView(banner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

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
                chips[i].background = glass(
                    radiusDp = R_PILL,
                    fill = if (active) dpPal.blue else dpPal.glassInner,
                    stroke = if (active) dpPal.blueRim else dpPal.hairline,
                    sheen = active,
                    sheenColor = dpPal.sheen
                )
                chips[i].setTextColor(if (active) Color.WHITE else dpPal.blueText)
            }
        }

        for (i in presets.indices) {
            val minutes = presets[i]
            val chip = text("$minutes دقیقه", 12f, dpPal.blueText, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                elevation = 0f
                setOnClickListener {
                    input.setText(minutes.toString())
                    input.setSelection(input.text.length)
                    updateChipSelection(minutes)
                }
            }
            pressable(chip)
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i < presets.lastIndex) marginEnd = dp(8)
                }
            )
            chips.add(chip)
        }
        updateChipSelection(15L)

        container.addView(chipRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        container.addView(input, LinearLayout.LayoutParams(-1, -2))

        showDialog(
            dialogBuilder()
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
                dialogBuilder()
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
            dialogBuilder()
                .setTitle("پایان زودهنگام تست")
                .setMessage("چون حالت سخت‌گیرانه فعال است، خروج زودهنگام فقط با رمز فرد مورد اعتماد (بدون مصرف سهمیه آزادی ۴۸ ساعته) یا انتظار تا پایان تایمر ممکن است.")
                .setView(dialogInputWrap(code))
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

    // Dim glass buttons for pure-black night screen: intentionally NO pressable() animation
    private fun nightButton(
        parent: LinearLayout,
        label: String,
        fillColor: Int = Color.argb(0x18, 255, 255, 255),
        strokeColor: Int = Color.argb(0x22, 255, 255, 255),
        callback: () -> Unit
    ) {
        val b = text(label, 15f, Color.rgb(236, 241, 250), true).apply {
            gravity = Gravity.CENTER
            background = glass(
                radiusDp = R_INNER,
                fill = fillColor,
                stroke = strokeColor,
                sheen = false
            )
            setPadding(dp(16), dp(16), dp(16), dp(16))
            elevation = 0f
            setOnClickListener { callback() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun buttonIn(parent: LinearLayout, label: String, primary: Boolean, callback: () -> Unit) {
        val b = text(label, 14f, if (primary) Color.WHITE else p.blueText, true).apply {
            gravity = Gravity.CENTER
            background = if (primary) {
                glass(radiusDp = R_PILL, fill = p.blue, stroke = p.blueRim, sheen = true)
            } else {
                glass(radiusDp = R_PILL, fill = p.blueGlow, stroke = p.blueRim, sheen = false)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = 0f
            setOnClickListener { callback() }
        }
        pressable(b)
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
                dialogBuilder()
                    .setTitle("خروج اضطراری از Device Owner")
                    .setMessage("این اقدام بدون نیاز به فکتوری‌ریست، وضعیت Device Owner را مستقیماً لغو می‌کند. رمز فرد مورد اعتماد را وارد کن.")
                    .setView(dialogInputWrap(code))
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
                dialogBuilder()
                    .setTitle("خروج اضطراری از Device Owner")
                    .setMessage("هنوز رمز فرد مورد اعتماد تعریف نشده است. برای لغو مستقیم Device Owner بدون فکتوری‌ریست، عبارت «خروج» را بنویس.")
                    .setView(dialogInputWrap(confirmInput))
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

    private fun textInput(hint: String, password: Boolean = false): EditText {
        val dpPal = dialogPalette()
        return EditText(this).apply {
            this.hint = hint
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            isSingleLine = true
            setTextColor(dpPal.ink)
            setHintTextColor(dpPal.muted)
            textSize = 14f
            typeface = regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
            background = glass(
                radiusDp = R_INNER,
                fill = dpPal.glassInner,
                stroke = dpPal.hairline,
                sheen = false
            )
            setPadding(dp(16), dp(12), dp(16), dp(12))
            elevation = 0f
        }
    }

    private fun dialogInputWrap(field: View): LinearLayout = vertical().apply {
        setPadding(dp(20), dp(12), dp(20), dp(4))
        addView(field, LinearLayout.LayoutParams(-1, -2))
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
            dialogBuilder()
                .setTitle("بررسی هشدار زمان")
                .setMessage("اول مطمئن شو تاریخ و ساعت خودکار دستگاه صحیح است. این اقدام با رمز فرد مورد اعتماد انجام می‌شود.")
                .setView(dialogInputWrap(code))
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
            dialogBuilder()
                .setTitle("فعال‌سازی آزادی ۴۸ ساعته")
                .setMessage("رمز را فقط یک بار برای این دوره می‌توان استفاده کرد. حذف برنامه آزاد نمی‌شود.")
                .setView(dialogInputWrap(code))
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
            dialogBuilder()
                .setTitle("تعریف رمز فرد مورد اعتماد")
                .setMessage("رمز را با یک کانال امن به فرد مورد اعتماد بسپار. رمز خام ذخیره نمی‌شود.")
                .setView(dialogInputWrap(input))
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
                    dialogBuilder()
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
            dialogBuilder()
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
            dialogBuilder()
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
            dialogBuilder()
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
            dialogBuilder()
                .setTitle("تماس")
                .setView(dialogInputWrap(input))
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
        val panel = vertical().apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val number = textInput("شماره گیرنده").apply {
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val message = textInput("متن پیامک").apply {
            isSingleLine = false
            minLines = 3
            gravity = Gravity.TOP or Gravity.RIGHT
        }
        panel.addView(number, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(message, LinearLayout.LayoutParams(-1, -2))
        showDialog(
            dialogBuilder()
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

    private fun dialogBuilder(): AlertDialog.Builder =
        AlertDialog.Builder(this, dialogPalette().dialogThemeRes)

    private fun showDialog(builder: AlertDialog.Builder) {
        if (!isUiActive()) return
        activeDialog?.dismiss()
        val dialog = builder.create()
        activeDialog = dialog
        dialog.show()
        styleDialog(dialog)
    }

    // Applies Liquid Glass inset background, conditional API 31+ window blur with opaque fallback, and button styling
    private fun styleDialog(dialog: AlertDialog) {
        val dpPal = dialogPalette()
        val isNight = showingNightScreen == true
        val win = dialog.window
        if (win != null) {
            win.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            val supportsBlur = !isNight &&
                Build.VERSION.SDK_INT >= 31 &&
                windowManager.isCrossWindowBlurEnabled &&
                !isLowRamDevice
            val bgFill = if (supportsBlur) dpPal.dialogBlur else dpPal.dialogSolid
            val glassBg = glass(
                radiusDp = R_DIALOG,
                fill = bgFill,
                stroke = dpPal.hairline,
                sheen = !isNight,
                sheenColor = dpPal.sheen
            )
            win.setBackgroundDrawable(InsetDrawable(glassBg, dp(16)))
            if (supportsBlur && Build.VERSION.SDK_INT >= 31) {
                runCatching { win.setBackgroundBlurRadius(dp(28)) }
            }
        }

        val titleId = resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) {
            dialog.findViewById<TextView>(titleId)?.apply {
                setTextColor(dpPal.ink)
                typeface = boldTypeface
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(dpPal.muted)
            typeface = regularTypeface
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(dpPal.blueText)
            typeface = boldTypeface
            isAllCaps = false
            if (!isNight) pressable(this)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            setTextColor(dpPal.muted)
            typeface = regularTypeface
            isAllCaps = false
            if (!isNight) pressable(this)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            setTextColor(dpPal.blueText)
            typeface = boldTypeface
            isAllCaps = false
            if (!isNight) pressable(this)
        }
    }

    private fun alert(message: String) {
        showDialog(dialogBuilder().setMessage(message).setPositiveButton("باشه", null))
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

        private const val R_CARD = 28
        private const val R_INNER = 18
        private const val R_PILL = 24
        private const val R_BAR = 32
        private const val R_NAV_PILL = 24
        private const val R_DIALOG = 32
        private const val SHEEN_HEIGHT_DP = 40
        private const val NAV_BAR_HEIGHT_DP = 64
        private const val NAV_BAR_BOTTOM_MARGIN_DP = 12

        private val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)

        private val CLOCK_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("fa-IR"))
                .withZone(PrayerClock.zone)
    }
}

/** Theme color tokens for Dark Liquid Glass (default) and classic Light palettes. */
internal data class Palette(
    val isDark: Boolean,
    val bg: Int,
    val bgTop: Int,
    val bgBottom: Int,
    val blobBlue: Int,
    val blobIndigo: Int,
    val ink: Int,
    val muted: Int,
    val blue: Int,
    val blueText: Int,
    val blueGlow: Int,
    val blueRim: Int,
    val pale: Int,
    val line: Int,
    val green: Int,
    val greenBg: Int,
    val amber: Int,
    val amberBg: Int,
    val warnFill: Int,
    val warnTitle: Int,
    val lockWarnFill: Int,
    val glassFill: Int,
    val glassInner: Int,
    val glassBar: Int,
    val hairline: Int,
    val sheen: Int,
    val dialogSolid: Int,
    val dialogBlur: Int,
    val disabled: Int,
    val heroA: Int,
    val heroB: Int,
    val heroStateFill: Int,
    val heroSub: Int,
    val dialogThemeRes: Int
) {
    companion object {
        val DarkPalette = Palette(
            isDark = true,
            bg = Color.rgb(8, 12, 22),
            bgTop = Color.rgb(12, 18, 34),
            bgBottom = Color.rgb(6, 9, 18),
            blobBlue = Color.argb(0x30, 61, 101, 237),
            blobIndigo = Color.argb(0x28, 88, 72, 214),
            ink = Color.rgb(236, 241, 250),
            muted = Color.rgb(143, 157, 177),
            blue = Color.rgb(61, 101, 237),
            blueText = Color.rgb(124, 155, 255),
            blueGlow = Color.argb(0x38, 61, 101, 237),
            blueRim = Color.argb(0x5C, 124, 155, 255),
            pale = Color.argb(0x2E, 61, 101, 237),
            line = Color.argb(0x1A, 255, 255, 255),
            green = Color.rgb(52, 201, 152),
            greenBg = Color.argb(0x2B, 52, 201, 152),
            amber = Color.rgb(245, 181, 92),
            amberBg = Color.argb(0x2E, 245, 181, 92),
            warnFill = Color.argb(0x26, 245, 130, 80),
            warnTitle = Color.rgb(255, 171, 122),
            lockWarnFill = Color.argb(0x24, 245, 181, 92),
            glassFill = Color.argb(0x1F, 255, 255, 255),
            glassInner = Color.argb(0x14, 255, 255, 255),
            glassBar = Color.argb(0xE0, 24, 31, 49),
            hairline = Color.argb(0x2E, 255, 255, 255),
            sheen = Color.argb(0x1F, 255, 255, 255),
            dialogSolid = Color.rgb(20, 27, 44),
            dialogBlur = Color.argb(0xD4, 20, 27, 44),
            disabled = Color.argb(0x14, 255, 255, 255),
            heroA = Color.argb(0x26, 255, 255, 255),
            heroB = Color.argb(0x16, 130, 158, 255),
            heroStateFill = Color.argb(0x24, 61, 101, 237),
            heroSub = Color.rgb(184, 198, 224),
            dialogThemeRes = android.R.style.Theme_Material_Dialog_Alert
        )

        // Preserves the exact prior light palette tokens with crisp frosted surfaces
        val LightPalette = Palette(
            isDark = false,
            bg = Color.rgb(246, 248, 253),
            bgTop = Color.rgb(246, 248, 253),
            bgBottom = Color.rgb(238, 242, 252),
            blobBlue = Color.argb(0x16, 61, 101, 237),
            blobIndigo = Color.argb(0x12, 99, 102, 241),
            ink = Color.rgb(25, 36, 56),
            muted = Color.rgb(116, 129, 148),
            blue = Color.rgb(61, 101, 237),
            blueText = Color.rgb(61, 101, 237),
            blueGlow = Color.rgb(234, 240, 255),
            blueRim = Color.argb(0x3D, 61, 101, 237),
            pale = Color.rgb(234, 240, 255),
            line = Color.rgb(234, 238, 245),
            green = Color.rgb(22, 158, 119),
            greenBg = Color.rgb(230, 249, 241),
            amber = Color.rgb(167, 106, 40),
            amberBg = Color.rgb(255, 244, 227),
            warnFill = Color.rgb(255, 241, 233),
            warnTitle = Color.rgb(164, 76, 30),
            lockWarnFill = Color.rgb(255, 247, 234),
            glassFill = Color.argb(0xE0, 255, 255, 255),
            glassInner = Color.argb(0xB8, 241, 245, 252),
            glassBar = Color.argb(0xEB, 255, 255, 255),
            hairline = Color.argb(0x1E, 25, 36, 56),
            sheen = Color.argb(0x55, 255, 255, 255),
            dialogSolid = Color.WHITE,
            dialogBlur = Color.argb(0xDC, 255, 255, 255),
            disabled = Color.rgb(246, 248, 253),
            heroA = Color.argb(0xEB, 255, 255, 255),
            heroB = Color.argb(0xD4, 234, 240, 255),
            heroStateFill = Color.rgb(234, 240, 255),
            heroSub = Color.rgb(116, 129, 148),
            dialogThemeRes = android.R.style.Theme_Material_Light_Dialog_Alert
        )

        var current: Palette = DarkPalette
    }
}

/**
 * Responsive window backdrop rendering vertical gradient plus two radial color glows
 * sized dynamically in onBoundsChange so rotation and aspect changes stay proportional.
 */
private class AppBackdropDrawable(private val palette: Palette) : Drawable() {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomRightPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val maxDim = maxOf(w, h)

        basePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            palette.bgTop,
            palette.bgBottom,
            Shader.TileMode.CLAMP
        )
        topLeftPaint.shader = RadialGradient(
            w * 0.16f,
            h * 0.12f,
            maxDim * 0.58f,
            palette.blobBlue,
            palette.blobBlue and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        bottomRightPaint.shader = RadialGradient(
            w * 0.86f,
            h * 0.82f,
            maxDim * 0.62f,
            palette.blobIndigo,
            palette.blobIndigo and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawRect(b, basePaint)
        canvas.drawRect(b, topLeftPaint)
        canvas.drawRect(b, bottomRightPaint)
    }

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        topLeftPaint.alpha = alpha
        bottomRightPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        topLeftPaint.colorFilter = colorFilter
        bottomRightPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
