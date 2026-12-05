package ir.night.guard

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.provider.Settings
import java.time.Duration
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.shadows.ShadowSystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE)
class StrictModeTest {
    @Test
    fun clearingBothCacheDirectoriesPreservesProtectionAndRecovery() {
        val app = RuntimeEnvironment.getApplication()
        val store = GuardStore(app)
        store.armed = true
        store.selectedPackages = setOf("example.reader")
        store.startGrace(100000L)
        val secret = "local-regression-credential".toCharArray()
        SecretStore(app).configure(secret, null)

        for (dir in listOf(app.cacheDir, app.createDeviceProtectedStorageContext().cacheDir)) {
            dir.resolve("temporary").writeText("cache")
            dir.listFiles()!!.forEach { assertTrue(it.deleteRecursively()) }
        }

        val reopened = GuardStore(app)
        assertTrue(reopened.armed)
        assertEquals(setOf("example.reader"), reopened.selectedPackages)
        assertTrue(reopened.everUsedRecovery)
        assertEquals(100000L + NativePolicy.GRACE_DURATION_SECONDS, reopened.graceEndSeconds)
        assertTrue(SecretStore(app).verify(secret))
    }

    @Test
    fun strictSettingsPersistIndependentlyOfNightSchedule() {
        val app = RuntimeEnvironment.getApplication()
        val store = GuardStore(app)
        store.strictMode = true
        store.rejectCalls = true
        store.muteMessages = true

        val reopened = GuardStore(app)
        assertFalse(reopened.armed)
        assertTrue(reopened.strictMode)
        assertTrue(reopened.rejectCalls)
        assertTrue(reopened.muteMessages)
    }

    @Test
    fun wallClockChangesAndProcessRestartPreserveSessionDuration() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val store = GuardStore(app)
        store.startTestLock(10_000, 60)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        assertEquals(20_040L, GuardStore(app).sessionEndSeconds(20_000_000L, persist = true))
        assertEquals(5_040L, store.sessionEndSeconds(5_000_000L, persist = true))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(40))
        assertEquals(5_040L, store.sessionEndSeconds(5_040_000L))
    }

    @Test
    fun legacyAndRebootedSessionsKeepOnlyTheirRemainingTime() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 3)
        val prefs = app.createDeviceProtectedStorageContext().getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)
        prefs.edit().putLong("test_lock_end_sec", 10_060L).commit()
        val store = GuardStore(app)
        assertEquals(10_060L, store.sessionEndSeconds(10_020_000L, persist = true))
        assertEquals(5_040L, store.sessionEndSeconds(5_000_000L, persist = true))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 4)
        val restarted = GuardStore(app)
        assertEquals(5_040L, restarted.sessionEndSeconds(5_030_000L, persist = true))
        assertEquals(10_010L, restarted.sessionEndSeconds(10_000_000L))
        restarted.clearTestLock()
        assertEquals(0L, restarted.sessionEndSeconds(12_000_000L))
    }

    @Test
    fun strictSessionRequiresTrustedCodeEvenWhenNightScheduleIsOff() {
        val app = RuntimeEnvironment.getApplication()
        val controller = PolicyCoordinator(app)
        controller.store.strictMode = true
        controller.startTestLock(1)
        assertThrows(IllegalStateException::class.java) { controller.stopTestLock() }
        val code = "correct-local-code".toCharArray()
        SecretStore(app).configure(code, null)
        assertThrows(IllegalStateException::class.java) { controller.stopTestLock("incorrect".toCharArray()) }
        assertTrue(controller.snapshot().has(NativePolicy.TEST_LOCK))
        assertFalse(controller.stopTestLock(code).has(NativePolicy.TEST_LOCK))
        assertFalse(controller.store.everUsedRecovery)
    }

    @Test
    fun overlayReturnsAfterCallAndExpiresWithoutWindowEventOrAlarm() {
        val service = Robolectric.buildService(FocusAccessibilityService::class.java).create().get()
        Settings.Global.putInt(service.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val store = GuardRuntime.coordinator(service).store
        store.startTestLock(System.currentTimeMillis() / 1000L, 60L)
        val audio = service.getSystemService(AudioManager::class.java)!!
        val windows = Shadow.extract<ShadowWindowManagerImpl>(service.getSystemService(WindowManager::class.java))
        val main = shadowOf(Looper.getMainLooper())
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(true)
        shadowOf(service.getSystemService(KeyguardManager::class.java)!!).setKeyguardLocked(false)
        GuardRuntime.focusService = service
        try {
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "example.reader"
            }
            service.onAccessibilityEvent(event)
            assertEquals(1, windows.views.size)
            service.onAccessibilityEvent(event)
            assertEquals(1, windows.views.size)
            audio.mode = AudioManager.MODE_IN_CALL
            service.refresh()
            assertTrue(windows.views.isEmpty())
            audio.mode = AudioManager.MODE_NORMAL
            main.idleFor(Duration.ofSeconds(3))
            assertEquals(1, windows.views.size)
            main.idleFor(Duration.ofSeconds(59))
            assertTrue(windows.views.isEmpty())
        } finally {
            service.onDestroy()
            GuardRuntime.policyExecutor.submit {}.get()
            main.idle()
        }
    }

    @Test
    fun inactiveNightScheduleDoesNotAllowDisablingStrictModeAfterNoonWindow() {
        val controller = PolicyCoordinator(RuntimeEnvironment.getApplication())
        controller.setStrictMode(true)
        controller.store.savePrayerTime(PrayerClock.nowInTehran().toLocalDate().toString(),
            System.currentTimeMillis() / 1000L - 1800L, PrayerClock.SOURCE_ONLINE)
        assertThrows(IllegalStateException::class.java) { controller.setStrictMode(false) }
        assertTrue(controller.store.strictMode)
    }

    @Test
    fun rebootDoesNotReportRollbackFromPreviousBootUptime() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        assertFalse(GuardStore(app).clockSuspect(1_000_000L))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        val restarted = GuardStore(app)
        assertFalse(restarted.clockSuspect(1_100_000L))
        assertTrue(restarted.clockSuspect(500_000L))
    }
}
