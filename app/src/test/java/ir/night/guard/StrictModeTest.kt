package ir.night.guard

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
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
}
