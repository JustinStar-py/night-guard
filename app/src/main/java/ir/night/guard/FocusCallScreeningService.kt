package ir.night.guard

import android.telecom.Call
import android.telecom.CallScreeningService

class FocusCallScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val reject = runCatching {
            val controller = GuardRuntime.coordinator(this)
            GuardRuntime.focusService != null && controller.store.rejectCalls && controller.isStrictFocus() &&
                !details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)
        }.getOrDefault(false)
        respondToCall(
            details,
            CallResponse.Builder()
                .setDisallowCall(reject)
                .setRejectCall(reject)
                .build()
        )
    }
}
