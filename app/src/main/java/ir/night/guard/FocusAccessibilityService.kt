package ir.night.guard

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class FocusAccessibilityService : AccessibilityService() {
    private val controller by lazy { GuardRuntime.coordinator(this) }
    private val windows by lazy { getSystemService(WindowManager::class.java) }
    private var foregroundPackage: String? = null
    private var overlay: View? = null
    private var exemptions = emptySet<String>()
    private var lastResolution = Long.MIN_VALUE
    private var screenReceiverRegistered = false
    private var lastLockAttempt = -1_000L

    private val boundaryTick = Runnable {
        boundaryAt = null
        // Refresh the visible window even if an inexact system alarm arrives late.
        refresh()
        GuardRuntime.policyExecutor.execute { controller.reconcile("visible-boundary") }
    }
    private var boundaryAt: Long? = null
    private val callCheck = Runnable { refresh() }

    private fun scheduleVisibleBoundary(next: Long?) {
        if (next == boundaryAt) return
        GuardRuntime.mainHandler.removeCallbacks(boundaryTick)
        boundaryAt = next
        if (next != null) {
            GuardRuntime.mainHandler.postDelayed(boundaryTick, (next - System.currentTimeMillis()).coerceAtLeast(1L))
        }
    }

    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    scheduleVisibleBoundary(null)
                    GuardRuntime.mainHandler.removeCallbacks(callCheck)
                    removeOverlay()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> refresh(afterWake = true)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        GuardRuntime.focusService = this
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenEvents, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenEvents, filter)
            }
            screenReceiverRegistered = true
        }
        GuardRuntime.policyExecutor.execute {
            controller.reconcile("focus-service-connected", forceApply = true)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Ignore the service's own overlay events while keeping native navigation and lock screen available.
        if (pkg == packageName && overlay != null &&
            event.className?.toString() != MainActivity::class.java.name) return
        foregroundPackage = pkg
        refresh()
    }

    fun refresh(afterWake: Boolean = false) {
        if (GuardRuntime.focusService !== this) return
        val snapshot = controller.snapshot()
        val session = controller.isKioskActive(snapshot)
        val foreground = foregroundPackage
        val selectedBlocked = controller.store.armed && snapshot.has(NativePolicy.BLOCK_SELECTED) &&
            foreground != null && foreground in controller.store.selectedPackages
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
        val audioMode = getSystemService(AudioManager::class.java)?.mode
        val callActive = audioMode == AudioManager.MODE_RINGTONE ||
            audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION
        scheduleVisibleBoundary(if (interactive) PolicyScheduler.nextBoundaryMillis(snapshot, controller.store) else null)
        GuardRuntime.mainHandler.removeCallbacks(callCheck)
        if (interactive && !locked && callActive && (session || selectedBlocked)) {
            // A call can end without changing the foreground window, including on Android 10.
            GuardRuntime.mainHandler.postDelayed(callCheck, 2_000L)
        }
        if (locked || !interactive || callActive) {
            removeOverlay()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (lastResolution == Long.MIN_VALUE || now - lastResolution >= 30_000L) {
            exemptions = controller.safeCommunicationPackages()
            lastResolution = now
        }
        val canRelockOwnScreen = afterWake && session && controller.store.strictMode && foreground == packageName
        val display = NativePolicy.focusDisplay(
            focusSession = session,
            strictMode = controller.store.strictMode,
            selectedAppBlocked = selectedBlocked,
            exemptWindow = foreground == null || (foreground in exemptions && !canRelockOwnScreen)
        )
        when (display) {
            NativePolicy.FocusDisplay.NORMAL -> removeOverlay()
            NativePolicy.FocusDisplay.OVERLAY -> showOverlay()
            NativePolicy.FocusDisplay.LOCK_SCREEN -> {
                if (now - lastLockAttempt >= 500L) {
                    lastLockAttempt = now
                    if (performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)) removeOverlay() else showOverlay()
                }
            }
        }
    }

    private fun showOverlay() {
        if (overlay != null || windows == null) return
        val content = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 24, 32, 24)
            setBackgroundColor(Color.rgb(12, 16, 24))
            addView(TextView(context).apply {
                text = "وقتِ تمرکز"
                textSize = 34f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            })
            addView(TextView(context).apply {
                text = "این برنامه در زمان تمرکز محدود است."
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(190, 204, 221))
                setPadding(0, 12, 0, 28)
            })
            addView(Button(context).apply {
                text = "بازکردن هایپر فوکوس"
                setOnClickListener {
                    runCatching {
                        startActivity(Intent(this@FocusAccessibilityService, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE
        )
        runCatching { windows?.addView(content, params) }.onSuccess { overlay = content }
    }

    private fun removeOverlay() {
        val content = overlay ?: return
        overlay = null
        runCatching { windows?.removeViewImmediate(content) }
    }

    override fun onInterrupt() = removeOverlay()

    override fun onDestroy() {
        scheduleVisibleBoundary(null)
        GuardRuntime.mainHandler.removeCallbacks(callCheck)
        if (GuardRuntime.focusService === this) {
            GuardRuntime.focusService = null
            val app = applicationContext
            GuardRuntime.policyExecutor.execute {
                if (GuardRuntime.focusService == null) {
                    runCatching { MessageQuietMode.reconcile(app, controller.store, strictFocus = false) }
                }
            }
        }
        removeOverlay()
        if (screenReceiverRegistered) unregisterReceiver(screenEvents)
        super.onDestroy()
    }
}
