package ir.night.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import java.time.ZonedDateTime

private const val TAG = "GuardPolicy"

data class GuardSnapshot(
    val flags: Int,
    val noonSeconds: Long,
    val nowSeconds: Long,
    val clockSuspect: Boolean,
    val isNativeAvailable: Boolean,
    val testLockEndSeconds: Long
) {
    fun has(bit: Int): Boolean = flags and bit != 0
}

data class AppEntry(
    val packageName: String,
    val label: String
)

class PolicyCoordinator(context: Context) {
    private val appContext = context.applicationContext
    val store = GuardStore(appContext)
    fun snapshot(persistClock: Boolean = false): GuardSnapshot {
        val nowMillis = System.currentTimeMillis()
        val tehran = java.time.Instant.ofEpochMilli(nowMillis).atZone(PrayerClock.zone)
        val now = nowMillis / 1000L
        val noon = PrayerClock.noonEpochSeconds(store, tehran.toLocalDate(), persistEstimate = persistClock)
        val suspect = store.clockSuspect(persistCheckpoint = persistClock)
        val minute = tehran.hour * 60 + tehran.minute
        val testEnd = store.sessionEndSeconds(nowMillis, persist = persistClock)
        val flags = NativePolicy.evaluate(now, noon, minute, store.graceEndSeconds, suspect, testEnd)
        return GuardSnapshot(flags, noon, now, suspect, NativePolicy.available, testEnd)
    }

    fun isRealNightActive(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        store.armed && s.has(NativePolicy.NIGHT_KIOSK)

    fun isKioskActive(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        isRealNightActive(s) || s.has(NativePolicy.TEST_LOCK)

    fun canEdit(s: GuardSnapshot = snapshot(persistClock = false)): Boolean =
        !store.armed || s.has(NativePolicy.SETTINGS_ALLOWED)

    fun setStrictMode(enabled: Boolean) {
        val s = snapshot(persistClock = true)
        check(canEdit(s) && (enabled || !store.strictMode || s.has(NativePolicy.SETTINGS_ALLOWED))) {
            "خاموش‌کردن حالت سخت‌گیرانه فقط از ۳۰ دقیقه قبل تا ۳۰ دقیقه بعد از اذان ظهر یزد مجاز است."
        }
        store.strictMode = enabled
    }

    fun requireEditable() {
        check(canEdit(snapshot(persistClock = true))) { "زمان مجاز تغییر تنظیمات پایان یافته است." }
    }

    // Starts a bounded test lock outside real night hours and triggers reconciliation
    @Synchronized
    fun startTestLock(durationMinutes: Long): GuardSnapshot {
        require(
            durationMinutes in NativePolicy.MIN_TEST_DURATION_MINUTES..NativePolicy.MAX_TEST_DURATION_MINUTES
        ) {
            "مدت تایمر تست باید بین ${NativePolicy.MIN_TEST_DURATION_MINUTES} تا ${NativePolicy.MAX_TEST_DURATION_MINUTES} دقیقه باشد."
        }
        val current = snapshot(persistClock = false)
        check(!isRealNightActive(current)) {
            "در زمان قفل واقعی شب (۲۳ تا ۰۵) امکان شروع تایمر تست وجود ندارد."
        }
        check(!current.has(NativePolicy.TEST_LOCK)) {
            "یک تایمر تست هم‌اکنون فعال است."
        }
        store.startTestLock(current.nowSeconds, durationMinutes * 60L)
        return reconcile("test-start", forceApply = true)
    }

    // Clears test lock expiry and reconciles without blindly lifting real night policies
    @Synchronized
    fun stopTestLock(password: CharArray? = null): GuardSnapshot {
        val current = snapshot()
        check(current.has(NativePolicy.TEST_LOCK) && !isRealNightActive(current)) {
            "جلسهٔ قابل توقفی فعال نیست."
        }
        if (store.strictMode || store.armed) {
            val secret = SecretStore(appContext)
            check(secret.isConfigured()) { "جلسه در پایان زمان انتخاب‌شده آزاد می‌شود." }
            check(!secret.isLockedOut()) { "تلاش‌های ناموفق زیاد بوده است. یک ساعت دیگر امتحان کن." }
            check(password != null && secret.verify(password)) { "رمز فرد مورد اعتماد درست نیست." }
        }
        store.clearTestLock()
        return reconcile("test-stop", forceApply = true)
    }

    @Synchronized
    fun redeemTrustedCode(password: CharArray): String {
        if (!store.armed) return "ابتدا محافظ را فعال کن."
        if (!GuardRuntime.isUserUnlocked(appContext)) {
            return "پس از اولین بازکردن قفل سیستم، رمز را وارد کن."
        }
        val s = snapshot(persistClock = true)
        val allowed = NativePolicy.canStartGrace(
            s.nowSeconds,
            store.graceEndSeconds,
            store.everUsedRecovery,
            store.earliestReuseSeconds,
            s.flags,
            s.clockSuspect
        )
        if (!allowed) {
            return "امکان استفاده مجدد از رمز فقط در پنجره ظهر بعد از پایان ۴۸ ساعت وجود دارد."
        }
        val secret = SecretStore(appContext)
        if (secret.isLockedOut()) {
            return "به دلیل تلاش‌های ناموفق زیاد، بررسی رمز موقتاً به مدت یک ساعت محدود شده است."
        }
        if (!secret.verify(password)) {
            return "رمز اشتباه است یا تلاش‌های زیاد موقتاً محدود شده‌اند."
        }
        store.startGrace(s.nowSeconds)
        reconcile("grace-start", forceApply = true)
        return "آزادی ۴۸ ساعته فعال شد؛ امکان تمدید ندارد."
    }

    @Synchronized
    fun reconcile(reason: String, forceApply: Boolean = false): GuardSnapshot {
        var snapshot = snapshot(persistClock = true)
        if (snapshot.testLockEndSeconds > 0L && snapshot.nowSeconds >= snapshot.testLockEndSeconds) {
            store.clearTestLock()
            snapshot = snapshot(persistClock = false)
        }
        PolicyScheduler.scheduleNext(appContext, snapshot, store, forceReschedule = forceApply)
        runCatching { MessageQuietMode.reconcile(appContext, store, isStrictFocus(snapshot)) }
            .onFailure { Log.w(TAG, "Notification policy unavailable during $reason", it) }
        val startingSession = reason == "test-start" || reason == "manual-arm"
        GuardRuntime.mainHandler.post { GuardRuntime.focusService?.refresh(afterWake = startingSession) }
        return snapshot
    }

    fun isStrictFocus(snapshot: GuardSnapshot = snapshot()): Boolean =
        isKioskActive(snapshot) && store.strictMode

    @Synchronized
    fun stopProtection(): GuardSnapshot {
        check(store.armed && canEdit(snapshot(persistClock = true))) {
            "خروج فقط در پنجره ظهر یزد در دسترس است."
        }
        store.armed = false
        return reconcile("stop-protection", forceApply = true)
    }

    fun safeCommunicationPackages(): Set<String> {
        val pm = appContext.packageManager
        val packages = LinkedHashSet<String>()

        val telecom = appContext.getSystemService(TelecomManager::class.java)
        telecom?.defaultDialerPackage?.let(packages::add)
        telecom?.systemDialerPackage?.let(packages::add)
        runCatching { Telephony.Sms.getDefaultSmsPackage(appContext) }.getOrNull()?.let(packages::add)

        val intents = listOf(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:123")),
            Intent(AlarmClock.ACTION_SET_ALARM),
            Intent("com.android.phone.EmergencyDialer.DIAL"),
            Intent("android.telephony.action.EMERGENCY_DIAL")
        )
        for (intent in intents) {
            resolveDefaultActivity(pm, intent)?.activityInfo?.packageName?.let(packages::add)
        }
        packages.add("android")
        packages.add("com.android.systemui")
        packages.add(appContext.packageName)
        resolveDefaultActivity(pm, Intent(android.provider.Settings.ACTION_SETTINGS))
            ?.activityInfo?.packageName?.let(packages::add)
        return packages
    }

    fun listUserLaunchableApps(): List<AppEntry> {
        val pm = appContext.packageManager
        val essential = safeCommunicationPackages()
        return queryUserLauncherApps(pm)
            .filterNot { it.packageName in essential }
            .map { appInfo ->
                AppEntry(
                    packageName = appInfo.packageName,
                    label = pm.getApplicationLabel(appInfo).toString()
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun queryUserLauncherApps(pm: PackageManager): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return activities
            .map { it.activityInfo.applicationInfo }
            .filter {
                it.packageName != appContext.packageName &&
                    it.flags and ApplicationInfo.FLAG_SYSTEM == 0
            }
            .distinctBy { it.packageName }
    }

    private fun resolveDefaultActivity(pm: PackageManager, intent: Intent): ResolveInfo? {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }

}

object PolicyScheduler {
    const val ACTION = "ir.night.guard.POLICY_ALARM"
    private const val REQUEST_CODE = 1001

    @Volatile
    private var lastScheduledTriggerMs: Long = 0L

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(alarmIntent(context))
        lastScheduledTriggerMs = 0L
    }

    /**
     * Schedule only the next actual policy-changing boundary to minimize CPU wakeups:
     * - While test lock is active: include testLockEndSeconds.
     * - While armed + grace active: include graceEndSeconds.
     * - While armed (no grace): include next 23:00 (sleep lock start) or 05:00 (sleep lock end).
     */
    fun scheduleNext(
        context: Context,
        s: GuardSnapshot,
        store: GuardStore,
        forceReschedule: Boolean = false
    ) {
        val next = nextBoundaryMillis(s, store)
        if (next == null) {
            cancel(context)
            return
        }
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        if (!forceReschedule && lastScheduledTriggerMs == next) return
        val pending = alarmIntent(context)
        try {
            if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            } else {
                Log.w(TAG, "Exact alarm permission absent; boundary can be late")
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            }
            lastScheduledTriggerMs = next
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not schedule exact alarm", e)
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            lastScheduledTriggerMs = next
        }
    }

    fun nextBoundaryMillis(s: GuardSnapshot, store: GuardStore): Long? {
        val nowMs = System.currentTimeMillis()
        val now = java.time.Instant.ofEpochSecond(s.nowSeconds).atZone(PrayerClock.zone)
        val candidates = ArrayList<Long>(3)
        if (s.has(NativePolicy.TEST_LOCK)) {
            candidates.add(NativePolicy.expiryAlarmMillis(s.testLockEndSeconds, nowMs))
        }
        if (store.armed) {
            if (s.has(NativePolicy.GRACE_ACTIVE)) {
                candidates.add(NativePolicy.expiryAlarmMillis(store.graceEndSeconds, nowMs))
            } else {
                candidates.add(nextClockMillis(now, 23, 0))
                candidates.add(nextClockMillis(now, 5, 0))
            }
        }
        return candidates.minOrNull()
    }

    /** Lightweight foreground refresh timer covering noon window, test countdown, and policy transitions. */
    fun nextUiRefreshDelayMillis(s: GuardSnapshot, store: GuardStore): Long {
        val nowMs = System.currentTimeMillis()
        val nowZdt = ZonedDateTime.now(PrayerClock.zone)
        val halfWindowMs = NativePolicy.PRAYER_WINDOW_HALF_SECONDS * 1000L
        val todayNoonMs = s.noonSeconds * 1000L
        val tomorrowNoonMs = PrayerClock.estimatedNoon(nowZdt.toLocalDate().plusDays(1)) * 1000L

        val candidates = listOf(
            nextClockMillis(nowZdt, 23, 0),
            nextClockMillis(nowZdt, 5, 0),
            todayNoonMs - halfWindowMs,
            todayNoonMs + halfWindowMs,
            tomorrowNoonMs - halfWindowMs,
            store.graceEndSeconds * 1000L,
            s.testLockEndSeconds * 1000L
        ).filter { it > nowMs }

        val target = candidates.minOrNull() ?: (nowMs + 30L * 60_000L)
        val maxDelay = if (s.has(NativePolicy.TEST_LOCK)) 15_000L else 60L * 60_000L
        return (target - nowMs + 500L).coerceIn(1_000L, maxDelay)
    }

    private fun nextClockMillis(now: ZonedDateTime, hour: Int, minute: Int): Long {
        var target = now.toLocalDate().atTime(hour, minute).atZone(PrayerClock.zone)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.toInstant().toEpochMilli()
    }
}
