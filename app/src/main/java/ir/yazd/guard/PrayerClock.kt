package ir.yazd.guard

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** Solar noon is available offline; remote API is accepted only if within a plausible range. */
object PrayerClock {
    val zone: ZoneId = ZoneId.of("Asia/Tehran")
    private const val API = "https://prayer.aviny.com/api/prayertimes/892"
    private const val YAZD_LONGITUDE = 54.36

    fun nowInYazd(): ZonedDateTime = ZonedDateTime.now(zone)

    fun noonEpochSeconds(store: GuardStore, day: LocalDate = nowInYazd().toLocalDate()): Long {
        if (store.prayerDay == day.toString() && store.prayerNoonSeconds > 0L) {
            return store.prayerNoonSeconds
        }
        val approx = estimatedNoon(day)
        store.prayerDay = day.toString()
        store.prayerNoonSeconds = approx
        store.prayerSource = "offline-estimate"
        return approx
    }

    /** NOAA approximation of equation of time, no misleading hard-coded prayer time. */
    fun estimatedNoon(day: LocalDate): Long {
        val days = if (day.isLeapYear) 366.0 else 365.0
        val gamma = 2.0 * PI / days * (day.dayOfYear - 1)
        val eot = 229.18 * (0.000075 + 0.001868 * cos(gamma) - 0.032077 * sin(gamma)
            - 0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma))
        val minutes = 720.0 - 4.0 * YAZD_LONGITUDE - eot + 3.5 * 60.0
        return day.atStartOfDay(zone).plusSeconds((minutes * 60).roundToLong()).toEpochSecond()
    }

    /** Call from a background thread. API response is not verified for city 892: sanity-check it. */
    fun refreshFromAviny(store: GuardStore) {
        val today = nowInYazd().toLocalDate()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            val body = root.optJSONObject("Data") ?: root.optJSONObject("data") ?: root
            val raw = listOf("Noon", "noon", "AzanZohr", "azanZohr")
                .firstNotNullOfOrNull { body.optString(it).takeIf { s -> s.isNotBlank() } }
                ?: return
            val time = LocalTime.parse(normalizeTime(raw))
            val proposed = today.atTime(time).atZone(zone).toEpochSecond()
            val approx = estimatedNoon(today)
            if (abs(proposed - approx) > 15 * 60) {
                Log.w("PrayerClock", "API 892 noon differs from Yazd estimate; ignored")
                return
            }
            // Do not allow a delayed network reply to overwrite another day's time.
            if (nowInYazd().toLocalDate() != today) return
            store.prayerDay = today.toString()
            store.prayerNoonSeconds = proposed
            store.prayerSource = "aviny-892"
        } catch (e: Exception) {
            Log.w("PrayerClock", "Prayer API unavailable; using offline estimate", e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun normalizeTime(raw: String): String {
        val match = Regex("(\\d{1,2}):(\\d{2})(?::(\\d{2}))?").find(raw)
            ?: error("Invalid prayer time: $raw")
        return "%02d:%02d:%02d".format(
            match.groupValues[1].toInt(), match.groupValues[2].toInt(),
            match.groupValues[3].ifBlank { "0" }.toInt()
        )
    }
}
