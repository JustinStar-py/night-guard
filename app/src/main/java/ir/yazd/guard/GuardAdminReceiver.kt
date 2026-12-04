package ir.yazd.guard

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class GuardAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i("GuardAdmin", "Device admin enabled")
        PolicyCoordinator(context).reconcile("admin-enabled")
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        Log.i("GuardAdmin", "Provisioning complete")
        PolicyCoordinator(context).reconcile("provisioned")
    }
}
