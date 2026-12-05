package ir.night.guard

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.service.notification.Condition
import android.service.notification.ZenPolicy

object MessageQuietMode {
    fun reconcile(context: Context, store: GuardStore, strictFocus: Boolean) {
        if (Build.VERSION.SDK_INT < 35) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.isNotificationPolicyAccessGranted) return

        val active = strictFocus && store.muteMessages && GuardRuntime.focusService != null
        val existing = store.messageRuleId?.let { id ->
            manager.getAutomaticZenRule(id)?.takeIf { it.isEnabled }?.let { id }
        }
        if (existing == null && !active) return
        // Leave an explicitly disabled rule under the user's control.
        if (existing == null && store.messageRuleId != null) return
        val condition = Uri.parse("condition://" + context.packageName + "/focus-messages")
        val id = existing ?: manager.addAutomaticZenRule(
            AutomaticZenRule.Builder("هایپر فوکوس — اعلان پیام‌ها", condition)
                .setConfigurationActivity(ComponentName(context, MainActivity::class.java))
                .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                .setZenPolicy(
                    ZenPolicy.Builder().allowAllSounds()
                        .allowMessages(ZenPolicy.PEOPLE_TYPE_NONE)
                        .allowConversations(ZenPolicy.CONVERSATION_SENDERS_NONE)
                        .build()
                )
                .build()
        ).also { store.messageRuleId = it }
        manager.setAutomaticZenRuleState(
            id,
            Condition(condition, "هایپر فوکوس", if (active) Condition.STATE_TRUE else Condition.STATE_FALSE)
        )
    }
}
