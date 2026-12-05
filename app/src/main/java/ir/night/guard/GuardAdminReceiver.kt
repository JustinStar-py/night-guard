package ir.night.guard

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class GuardAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin enabled")
        reconcileAsync(context, "admin-enabled")
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        Log.i(TAG, "Provisioning complete")
        reconcileAsync(context, "provisioned")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin disabled")
        val appContext = context.applicationContext
        val pending = goAsync()
        GuardRuntime.policyExecutor.execute {
            try {
                val controller = GuardRuntime.coordinator(appContext)
                if (!controller.isDeviceOwner) {
                    PolicyScheduler.cancel(appContext)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Admin disable cleanup failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun reconcileAsync(context: Context, reason: String) {
        val appContext = context.applicationContext
        val pending = goAsync()
        GuardRuntime.policyExecutor.execute {
            try {
                GuardRuntime.coordinator(appContext).reconcile(reason, forceApply = true)
            } catch (e: Exception) {
                Log.e(TAG, "Admin reconcile failed: $reason", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "GuardAdmin"
    }
}