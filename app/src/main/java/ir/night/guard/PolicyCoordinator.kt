package ir.night.guard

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
import java.time.Instant

private const val TAG = "GuardPolicy"

data class AppEntry(
    val packageName: String,
    val label: String,
    val system: Boolean
)

class PolicyCoordinator(context: Context, private val wallMillis: () -> Long = System::currentTimeMillis) {
    private val appContext = context.applicationContext
    val store = GuardStore(appContext)

    private val repository = store.repository
    val plans get() = repository.plans

    // Reuse the weekly occurrence list between boundaries on the accessibility hot path.
    private var cached: ProtectionSnapshot? = null
    private var cachedPlans: List<Plan>? = null
    private var cachedOffset = 0L

    @Synchronized
    fun snapshot(persistClock: Boolean = false): ProtectionSnapshot {
        val wall = wallMillis()
        val suspect = store.clockSuspect(wall, persistClock)
        val offset = store.scheduleOffset()
        val now = Instant.ofEpochMilli(wall + offset)
        val remaining = store.resolveTimerRemaining(wall, persistClock)
        val previous = cached
        val state = if (previous != null && cachedPlans === plans && previous.settings == repository.settings &&
            cachedOffset == offset && now >= previous.now && now < (previous.nextBoundary ?: Instant.MAX) &&
            !previous.timerActive && remaining == 0L) {
            previous.copy(now = now, clockSuspect = suspect)
        } else {
            PlanEngine.evaluate(plans, repository.settings, now, remaining, suspect).also {
                cached = it
                cachedPlans = plans
                cachedOffset = offset
            }
        }
        // AlarmManager uses wall time even while a running plan follows the elapsed clock.
        return if (offset == 0L) state else state.copy(nextBoundary = state.nextBoundary?.minusMillis(offset))
    }

    @Synchronized
    fun savePlan(plan: Plan, original: Plan? = null) {
        plan.validate()
        val current = plans.find { it.id == plan.id }
        check(current == original && snapshot(true).canEditPlan(plan.id)) { "طرح تغییر کرده یا قفل شده است." }
        repository.save(if (current == null) plans + plan else plans.map { if (it == current) plan else it })
        reconcile("plan", true)
    }

    @Synchronized
    fun deletePlan(plan: Plan) {
        check(plan in plans && snapshot(true).canEditPlan(plan.id)) { "حذف این طرح مجاز نیست." }
        repository.save(plans - plan)
        reconcile("delete", true)
    }

    @Synchronized
    fun updateSettings(next: ProtectionSettings, previous: ProtectionSettings) {
        val s = snapshot(true)
        check(s.settings == previous && s.canDisableMaster) { "تنظیمات تغییر کرده یا قفل شده‌اند." }
        repository.save(next)
        reconcile("settings", true)
    }

    @Synchronized
    fun startTimer(minutes: Int) {
        require(minutes in 1..120) { "مدت تایمر باید بین ۱ و ۱۲۰ دقیقه باشد." }
        check(!snapshot(true).timerActive) { "تایمر یک‌باره فعال است." }
        store.startTimer(wallMillis() / 1000, minutes * 60L)
        reconcile("timer", true)
    }

    @Synchronized
    fun reconcile(reason: String, forceApply: Boolean = false): ProtectionSnapshot {
        GuardRuntime.logLastProcessExit(appContext)
        store.cleanupAfterUnlock(appContext)
        val snapshot = snapshot(true)
        runCatching { PolicyScheduler.scheduleNext(appContext, snapshot, forceApply) }.onFailure {
            store.recordError("schedule", it)
            PolicyScheduler.scheduleFallback(appContext)
        }
        runCatching { GuardHeartbeat.sync(appContext, snapshot) }
            .onFailure { Log.w(TAG, "Heartbeat sync failed during $reason", it) }
        runCatching { FocusForegroundService.sync(appContext, snapshot) }
            .onFailure { Log.w(TAG, "Foreground/status notification sync failed during $reason", it) }
        runCatching { MessageQuietMode.reconcile(appContext, store, snapshot.strictFocusActive) }
            .onFailure { Log.w(TAG, "Notification policy unavailable during $reason", it) }
        GuardRuntime.mainHandler.post { GuardRuntime.focusService?.refresh() }
        return snapshot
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
        // Settings stays in this set so the app-picker never offers it as a blockable
        // app. It is NOT unconditionally exempt: FocusAccessibilityService only treats
        // it as exempt while sensitive protection is off (brief §10 blocks Settings
        // during a strict plan, a running timer, or global lock hours).
        packages.add("com.android.settings")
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
                    label = pm.getApplicationLabel(appInfo).toString(),
                    system = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    // H2: include launchable system apps (e.g., Chrome, YouTube) while excluding self and safeCommunicationPackages.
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
            .filter { it.packageName != appContext.packageName }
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
