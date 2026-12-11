package ir.night.guard

import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log

class FocusCallScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val reject = try {
            val controller = GuardRuntime.coordinator(this)
            val snapshot = controller.snapshot(persistClock = false)
            // M1: decide from store + snapshot so call screening does not fail open if AccessibilityService died.
            controller.store.rejectCalls &&
                controller.isStrictFocus(snapshot) &&
                !details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)
        } catch (t: Throwable) {
            Log.e(TAG, "Call screening evaluation failed", t)
            runCatching { GuardStore(applicationContext).recordError("onScreenCall", t) }
            false
        }
        Log.d(TAG, "onScreenCall: reject=$reject")
        respondToCall(
            details,
            CallResponse.Builder()
                .setDisallowCall(reject)
                .setRejectCall(reject)
                .build()
        )
    }

    companion object {
        private const val TAG = "GuardPolicy"
    }
}
