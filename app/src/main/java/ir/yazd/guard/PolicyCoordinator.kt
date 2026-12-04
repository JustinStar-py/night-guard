package ir.yazd.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.util.Log
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

private const val TAG = "GuardPolicy"

data class GuardSnapshot(
    val flags: Int,
    val noonSeconds: Long,
    val nowSeconds: Long,
    val clockSuspect: Boolean,
    val isNativeAvailable: Boolean
) {
    fun has(bit: Int): Boolean = flags and bit != 0
}

class PolicyCoordinator(private val context: Context) {
    val store = GuardStore(context)
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, GuardAdminReceiver::class.java)
    val isDeviceOwner: Boolean get() = dpm.isDeviceOwnerApp(context.packageName)

    fun snapshot(): GuardSnapshot {
        val yazd = PrayerClock.nowInYazd()
        val now = System.currentTimeMillis() / 1000L
        val noon = PrayerClock.noonEpochSeconds(store, yazd.toLocalDate())
        val suspect = store.clockSuspect()
        val minute = yazd.hour * 60 + yazd.minute
        val flags = NativePolicy.evaluate(now, noon, minute, store.graceEndSeconds, suspect)
        return GuardSnapshot(flags, noon, now, suspect, NativePolicy.available)
    }

    fun canEdit(s: GuardSnapshot = snapshot()): Boolean =
        !store.armed || s.has(NativePolicy.SETTINGS_ALLOWED)

    @Synchronized fun redeemTrustedCode(password: CharArray): String {
        if (!store.armed) return "ابتدا محافظ را فعال کن."
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            return "پس از اولین بازکردن قفل سیستم، رمز را وارد کن."
        }
        val s = snapshot()
        val allowed = NativePolicy.canStartGrace(s.nowSeconds, store.graceEndSeconds,
            store.everUsedRecovery, store.earliestReuseSeconds, s.flags, s.clockSuspect)
        if (!allowed) return "امکان استفاده مجدد از رمز فقط در پنجره ظهر بعد از پایان ۴۸ ساعت وجود دارد."
        val secret = SecretStore(context)
        if (!secret.verify(password)) return "رمز اشتباه است یا تلاش‌های زیاد موقتاً محدود شده‌اند."
        store.startGrace(s.nowSeconds)
        reconcile("grace-start")
        return "آزادی ۴۸ ساعته فعال شد؛ امکان تمدید ندارد."
    }

    /**
     * Re-evaluate at boot, user unlock, policy alarms and foreground launch.
     * IMPORTANT: persisted DPM restrictions, NOT this background process, protect the boot gap.
     */
    @Synchronized fun reconcile(reason: String): GuardSnapshot {
        val s = snapshot()
        if (!store.armed) {
            PolicyScheduler.scheduleNext(context, s, store)
            return s
        }
        if (!isDeviceOwner) {
            Log.e(TAG, "ARMED without Device Owner; cannot guarantee uninstall protection")
            PolicyScheduler.scheduleNext(context, s, store)
            return s
        }
        try {
            installStaticPolicies()
            val night = s.has(NativePolicy.NIGHT_KIOSK)
            setDynamicPolicies(night)
            reconcileSuspensions(night, s.has(NativePolicy.BLOCK_SELECTED))
            reconcilePrivateDnsAsync(desired = store.adultSiteFilter && !s.has(NativePolicy.GRACE_ACTIVE))
            val firstNight = night && (!store.lastNight || reason.startsWith("boot"))
            store.lastNight = night
            if (firstNight) {
                // Turn display off at entry; NOT a way to disable the hardware power button.
                try { dpm.lockNow() } catch (e: SecurityException) { Log.w(TAG, "lockNow", e) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Policy apply error; do not silently claim hardening", e)
        }
        PolicyScheduler.scheduleNext(context, s, store)
        return s
    }

    fun installStaticPolicies() {
        check(isDeviceOwner) { "Device Owner is required for hardening" }
        // Guard against the reboot -> fast uninstall race: DPM enforces this independently.
        dpm.setUninstallBlocked(admin, context.packageName, true)
        if (Build.VERSION.SDK_INT >= 30) {
            dpm.setUserControlDisabledPackages(admin, listOf(context.packageName))
            dpm.setAutoTimeEnabled(admin, true)
            dpm.setAutoTimeZoneEnabled(admin, true)
        }
        listOf(
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_CONFIG_DATE_TIME
        ).forEach { restriction ->
            try { dpm.addUserRestriction(admin, restriction) }
            catch (e: Exception) { Log.w(TAG, "Restriction unsupported: $restriction", e) }
        }
        // Intentionally DO NOT set DISALLOW_FACTORY_RESET or FRP: recovery must remain possible.
    }

    /** Cloudflare Families category DNS. Not a custom-site filter or bypass-proof VPN. */
    private fun reconcilePrivateDnsAsync(desired: Boolean) {
        if (store.adultFilterApplied == desired) return
        Thread({
            try {
                val result = if (desired) dpm.setGlobalPrivateDnsModeSpecifiedHost(
                    admin, "family.cloudflare-dns.com")
                else dpm.setGlobalPrivateDnsModeOpportunistic(admin)
                if (result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                    store.adultFilterApplied = desired
                } else {
                    Log.w(TAG, "Private DNS policy refused: $result")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Private DNS unavailable", e)
            }
        }, "guard-private-dns").start()
    }

    private fun setDynamicPolicies(night: Boolean) {
        val me = context.packageName
        if (night) {
            val allow = (setOf(me) + safeCommunicationPackages()).toTypedArray()
            dpm.setLockTaskPackages(admin, allow)
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, home,
                ComponentName(context, MainActivity::class.java))
            dpm.setStatusBarDisabled(admin, true)
        } else {
            dpm.setStatusBarDisabled(admin, false)
            dpm.clearPackagePersistentPreferredActivities(admin, me)
            dpm.setLockTaskPackages(admin, emptyArray())
        }
    }

    private fun safeCommunicationPackages(): Set<String> {
        val pm = context.packageManager
        val intents = listOf(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:123")),
            Intent("android.intent.action.SET_ALARM")
        )
        return intents.mapNotNull { i ->
            pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        }.filter { it != "android" && it != context.packageName }.toSet()
    }

    private fun installedNonSystemLaunchers(): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val activities = pm.queryIntentActivities(intent, 0)
        return activities.mapNotNull { ri ->
            val app = ri.activityInfo.applicationInfo
            if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0) null else app.packageName
        }.toSet()
    }

    private fun reconcileSuspensions(night: Boolean, blockSelected: Boolean) {
        val safe = safeCommunicationPackages() + context.packageName
        val desired = ((if (blockSelected) store.selectedPackages else emptySet()) +
            (if (night) installedNonSystemLaunchers() else emptySet())) - safe
        val previous = store.suspendedPackages
        val toUndo = (previous - desired).toTypedArray()
        val toApply = (desired - previous).toTypedArray()
        val actuallySuspended = previous.toMutableSet()
        if (toUndo.isNotEmpty()) {
            val failed = dpm.setPackagesSuspended(admin, toUndo, false).toSet()
            actuallySuspended.removeAll(toUndo.toSet() - failed)
            if (failed.isNotEmpty()) Log.w(TAG, "Could not unsuspend: $failed")
        }
        if (toApply.isNotEmpty()) {
            val failed = dpm.setPackagesSuspended(admin, toApply, true).toSet()
            actuallySuspended.addAll(toApply.toSet() - failed)
            if (failed.isNotEmpty()) Log.w(TAG, "Could not suspend: $failed")
        }
        store.suspendedPackages = actuallySuspended
    }

    /** Explicit uninstall flow, only inside verified noon window. Deprecated owner exit may fail. */
    @Suppress("DEPRECATION")
    fun requestCompleteRemoval(): Boolean {
        val s = snapshot()
        if (!s.has(NativePolicy.SETTINGS_ALLOWED) || !store.armed) return false
        if (!isDeviceOwner) return true
        try {
            // Remove DPC-controlled constraints before any attempt to relinquish ownership.
            dpm.setStatusBarDisabled(admin, false)
            dpm.setLockTaskPackages(admin, emptyArray())
            dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
            if (store.suspendedPackages.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, store.suspendedPackages.toTypedArray(), false)
                store.suspendedPackages = emptySet()
            }
            listOf(UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_DEBUGGING_FEATURES, UserManager.DISALLOW_CONFIG_DATE_TIME)
                .forEach { dpm.clearUserRestriction(admin, it) }
            if (Build.VERSION.SDK_INT >= 30) dpm.setUserControlDisabledPackages(admin, emptyList())
            // Restore opportunistic DNS on owner exit; may not restore a prior custom provider.
            runCatching { dpm.setGlobalPrivateDnsModeOpportunistic(admin) }
            dpm.setUninstallBlocked(admin, context.packageName, false)
            // Android 8+ deprecates this; it is NOT guaranteed to work on Android 16/HyperOS.
            dpm.clearDeviceOwnerApp(context.packageName)
            if (!isDeviceOwner) {
                store.armed = false
                return true
            }
        } catch (e: Exception) { Log.e(TAG, "Could not exit Device Owner", e) }
        return false
    }
}

object PolicyScheduler {
    const val ACTION = "ir.yazd.guard.POLICY_ALARM"
    fun scheduleNext(context: Context, s: GuardSnapshot, store: GuardStore) {
        val alarm = context.getSystemService(AlarmManager::class.java)
        val p = PendingIntent.getBroadcast(context, 1001,
            Intent(context, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val now = ZonedDateTime.now(PrayerClock.zone)
        fun nextClock(hour: Int, minute: Int): Long {
            var t = now.toLocalDate().atTime(hour, minute).atZone(PrayerClock.zone)
            if (!t.isAfter(now)) t = t.plusDays(1)
            return t.toInstant().toEpochMilli()
        }
        val todayNoon = PrayerClock.noonEpochSeconds(store, now.toLocalDate())
        val tomorrowNoon = PrayerClock.estimatedNoon(now.toLocalDate().plusDays(1))
        val nextTimes = listOf(
            nextClock(23, 0), nextClock(5, 0),
            todayNoon * 1000L - 30 * 60_000L,
            todayNoon * 1000L + 30 * 60_000L,
            tomorrowNoon * 1000L - 30 * 60_000L,
            store.graceEndSeconds * 1000L,
            System.currentTimeMillis() + 6 * 60 * 60_000L
        ).filter { it > System.currentTimeMillis() + 1000L }
        val next = nextTimes.minOrNull() ?: return
        try {
            if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p)
            } else {
                Log.w(TAG, "Exact alarm permission absent; boundary can be late")
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not schedule exact alarm", e)
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, p)
        }
    }
}
