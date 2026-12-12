package ir.night.guard

import android.animation.ValueAnimator
import android.app.*
import android.content.Intent
import android.os.*
import android.view.*
import android.widget.*
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    val controller by lazy { GuardRuntime.coordinator(this) }
    val store get() = controller.store
    lateinit var palette: PixelTheme
    lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private var tab = 0
    private var busy = false
    private var introShowing = false
    private var resumed = false
    var timerDraft = "۲۵"
    var countdown: TextView? = null
    private val tick = Runnable {
        val s = controller.snapshot()
        if (s.timerActive && countdown != null && s.nextBoundary == boundary) {
            countdown?.text = countdownText(s)
            schedule(s)
        } else render()
    }
    private var boundary: java.time.Instant? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        tab = state?.getInt("tab") ?: 0
        timerDraft = state?.getString("timerDraft") ?: timerDraft
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                navigateBack()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", tab)
        outState.putString("timerDraft", timerDraft)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Legacy Android")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        if (tab != 0) select(0)
        else if (!controller.snapshot().phoneLockActive) finish()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        render()
        if (store.needsIntro && !introShowing) intro()
        GuardRuntime.runPolicySafe(this, "resume") { controller.reconcile("resume", true) }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(tick)
        super.onPause()
    }

    fun select(index: Int) {
        tab = index
        render(true)
    }

    fun render(transition: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val position = if (!transition && ::scroll.isInitialized) scroll.scrollY else 0
        val s = controller.snapshot()
        palette = PixelTheme(store.themeMode == GuardStore.THEME_LIGHT)
        countdown = null
        val root = column().apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(palette.background)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                else insets.systemWindowInsets
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (palette.light) mask else 0, mask)
        }
        body = column().apply { setPadding(dp(16), dp(18), dp(16), dp(8)) }
        scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val nav = row().apply { setPadding(dp(10), dp(6), dp(10), dp(10)) }
        listOf("طرح‌ها", "تایمر", "تنظیمات").forEachIndexed { index, text ->
            nav.flex(action(text, tab == index) { select(index) }.apply { isSelected = index == tab })
        }
        root.addView(nav)
        when (tab) {
            0 -> home(s)
            1 -> timer(s)
            else -> settings(s)
        }
        setContentView(root)
        root.requestApplyInsets()
        val current = scroll
        current.post { current.scrollTo(0, position) }
        val motion = when {
            store.reducedMotion || !ValueAnimator.areAnimatorsEnabled() -> MotionTier.OFF
            getSystemService(ActivityManager::class.java)?.isLowRamDevice == true -> MotionTier.LITE
            else -> MotionTier.FULL
        }
        if (transition && motion != MotionTier.OFF) {
            body.alpha = .65f
            if (motion == MotionTier.FULL) body.translationY = dp(8).toFloat()
            body.animate().alpha(1f).translationY(0f).setDuration(160).start()
        }
        schedule(s)
    }

    private fun schedule(s: ProtectionSnapshot) {
        handler.removeCallbacks(tick)
        boundary = s.nextBoundary
        val delay = if (countdown != null) 1000L else 60000L
        if (resumed) handler.postDelayed(tick, (boundary?.toEpochMilli()?.minus(System.currentTimeMillis()) ?: delay)
            .coerceIn(50L, delay))
    }

    fun change(work: () -> Unit) {
        if (busy) {
            alert("ثبت تغییر قبلی در حال انجام است. دوباره تلاش کن.")
            return
        }
        busy = true
        GuardRuntime.policyExecutor.execute {
            val result = runCatching(work)
            runOnUiThread {
                busy = false
                if (!isFinishing && !isDestroyed) {
                    result.onFailure { alert(it.message ?: "ثبت تغییرات ممکن نشد.") }
                    render()
                }
            }
        }
    }

    fun safeStart(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { alert("این گزینه روی گوشی در دسترس نیست.") }
    }

    fun dialog() = AlertDialog.Builder(this, if (palette.light)
        android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert)

    fun alert(message: String) { dialog().setMessage(message).setPositiveButton("باشه", null).show() }

    fun confirm(message: String, ok: () -> Unit) {
        dialog().setMessage(message).setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید") { _, _ -> ok() }.show()
    }

    private fun intro(step: Int = 0) {
        introShowing = true
        val upgrade = store.upgradeNotice
        val text = if (upgrade) "خواب شبانه به طرح روزانه تبدیل شد. برنامه‌های منتخب قبلی در طرحی خاموش هستند. ساعت‌ها را بررسی و سپس طرح را روشن کن. اگر قبلاً توقف موقت داشتی، محافظت کلی خاموش مانده است. سخت‌گیری قبلی را می‌توانی در طرح تغییر بدهی."
            else if (step == 0) "برای گوشی یا برنامه‌ها یک طرح بساز. روزها و ساعت‌ها به وقت تهران هستند. از شروع گارد تا پایان طرح نمی‌توانی آن را تغییر بدهی."
            else "تایمر یک‌باره مستقل از طرح‌هاست و لغو نمی‌شود. برای اجرای محدودیت‌ها دسترسی‌پذیری را در تنظیمات بررسی کن."
        dialog().setTitle(if (upgrade) "طرح‌های قبلی" else "هایپر فوکوس")
            .setView(column().apply { addView(art(if (step == 0) R.drawable.pixel_plan else R.drawable.pixel_timer, 96)) })
            .setMessage(text).setCancelable(false)
            .setPositiveButton(if (upgrade || step == 1) "متوجه شدم" else "بعدی") { _, _ ->
                if (!upgrade && step == 0) intro(1) else change { store.acknowledgeIntro() }
            }.show()
    }
}
