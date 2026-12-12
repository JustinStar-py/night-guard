package ir.night.guard

import android.content.SharedPreferences
import java.time.DayOfWeek
import java.time.LocalTime
import org.json.JSONArray
import org.json.JSONObject

private fun encode(plans: List<Plan>): String {
    require(plans.distinctBy { it.id }.size == plans.size)
    val array = JSONArray()
    for (p in plans) {
        p.validate()
        array.put(JSONObject().put("id", p.id).put("name", p.name).put("type", p.type.name)
            .put("enabled", p.enabled).put("strict", p.strict).put("guard", p.guardMinutes)
            .put("start", p.startTime.toString()).put("end", p.endTime.toString())
            .put("days", JSONArray(p.days.map { it.value })).put("packages", JSONArray(p.packages)))
    }
    return array.toString()
}

private fun decode(raw: String): List<Plan> {
    val array = JSONArray(raw)
    return List(array.length()) { i ->
        val p = array.getJSONObject(i)
        val days = p.getJSONArray("days")
        val apps = p.getJSONArray("packages")
        Plan(p.getString("id"), p.getString("name"), PlanType.valueOf(p.getString("type")),
            p.getBoolean("enabled"), LocalTime.parse(p.getString("start")), LocalTime.parse(p.getString("end")),
            List(days.length()) { DayOfWeek.of(days.getInt(it)) }.toSet(), p.getBoolean("strict"),
            p.getInt("guard"), List(apps.length()) { apps.getString(it) }.toSet()).also { it.validate() }
    }
}

private object LegacyMigration {
    @Synchronized fun migrate(prefs: SharedPreferences) {
        if (prefs.getInt("schema_version", 0) >= 1) return
        val selected = prefs.getStringSet("selected", null).orEmpty().filter { it.isNotBlank() }.toSet()
        val legacy = listOf("armed", "selected", "strict_screen_lock", "test_lock_end_sec",
            "grace_end_sec", "prayer_day", "theme_mode", "last_wall").any(prefs::contains)
        val paused = prefs.getLong("grace_end_sec", 0) > System.currentTimeMillis() / 1000
        val strict = prefs.getBoolean("strict_screen_lock", true)
        val plans = buildList {
            if (legacy) add(Plan("legacy-night", "خواب شبانه", strict = strict))
            if (selected.isNotEmpty()) add(Plan("legacy-apps", "برنامه‌های منتخب قبلی",
                PlanType.APP_LOCK, enabled = false, packages = selected))
        }
        val json = encode(plans)
        check(decode(json) == plans)
        val edit = prefs.edit().putString("plans_json", json).putInt("schema_version", 1)
            .putBoolean("master_enabled", !paused && prefs.getBoolean("armed", false))
            .putBoolean("upgrade_notice", legacy)
        // The timer retains its existing monotonic deadline and boot checkpoint.
        for (key in prefs.all.keys) {
            if (key.startsWith("prayer_") || key.startsWith("grace_") ||
                key in listOf("ever_used", "earliest_reuse", "armed", "selected", "strict_screen_lock")) edit.remove(key)
        }
        check(edit.commit())
    }
}

class PlanRepository(private val prefs: SharedPreferences) {
    init { LegacyMigration.migrate(prefs) }
    @Volatile var plans = decode(checkNotNull(prefs.getString("plans_json", null)))
        private set
    @Volatile var settings = ProtectionSettings(prefs.getBoolean("master_enabled", false),
        LocalTime.parse(prefs.getString("hours_start", "23:00")!!),
        LocalTime.parse(prefs.getString("hours_end", "05:00")!!),
        prefs.getBoolean("reject_focus_calls", false), prefs.getBoolean("mute_focus_messages", false))
        private set

    internal fun save(next: List<Plan>) {
        val raw = encode(next)
        val verified = decode(raw)
        check(verified == next && prefs.edit().putString("plans_json", raw).commit())
        plans = verified
    }

    internal fun save(next: ProtectionSettings) {
        require(next.lockHoursStart != next.lockHoursEnd) { "شروع و پایان باید متفاوت باشند." }
        check(prefs.edit().putBoolean("master_enabled", next.masterEnabled)
            .putString("hours_start", next.lockHoursStart.toString())
            .putString("hours_end", next.lockHoursEnd.toString())
            .putBoolean("reject_focus_calls", next.rejectCalls)
            .putBoolean("mute_focus_messages", next.muteMessages).commit())
        settings = next
    }
}
