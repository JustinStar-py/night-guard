package ir.night.guard

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** Solar noon is available offline; remote API is accepted only if within a plausible range. */
object PrayerClock {
    val zone: ZoneId = ZoneId.of("Asia/Tehran")
    const val SOURCE_AVINY = "aviny-892"
    const val SOURCE_OFFLINE = "offline-estimate"

    private const val TAG = "PrayerClock"
    private const val API = "https://prayer.aviny.com/api/prayertimes/892"
    private const val TEHRAN_LONGITUDE = 51.42
    private const val MAX_API_DRIFT_SECONDS = 15L * 60L
    private const val RETRY_BACKOFF_MS = 30L * 60_000L
    private const val MAX_RESPONSE_CHARS = 65_536

    private val TIME_REGEX = Regex("(\\d{1,2}):(\\d{2})(?::(\\d{2}))?")
    private val lastAttemptElapsedMs = AtomicLong(0L)

    fun nowInTehran(): ZonedDateTime = ZonedDateTime.now(zone)

    fun noonEpochSeconds(
        store: GuardStore,
        day: LocalDate = nowInTehran().toLocalDate(),
        persistEstimate: Boolean = true
    ): Long {
        val dayKey = day.toString()
        if (store.prayerDay == dayKey && store.prayerNoonSeconds > 0L) {
            return store.prayerNoonSeconds
        }
        val approx = estimatedNoon(day)
        if (persistEstimate) {
            store.savePrayerTime(dayKey, approx, SOURCE_OFFLINE)
        }
        return approx
    }

    /** NOAA approximation of equation of time, no misleading hard-coded prayer time. */
    fun estimatedNoon(day: LocalDate): Long {
        val days = if (day.isLeapYear) 366.0 else 365.0
        val gamma = 2.0 * PI / days * (day.dayOfYear - 1)
        val eot = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) -
                0.032077 * sin(gamma) -
                0.014615 * cos(2 * gamma) -
                0.040849 * sin(2 * gamma)
            )
        val minutes = 720.0 - 4.0 * TEHRAN_LONGITUDE - eot + 3.5 * 60.0
        return day.atStartOfDay(zone).plusSeconds((minutes * 60.0).roundToLong()).toEpochSecond()
    }

    /**
     * Call from a background thread.
     * Skips network I/O when today's Aviny time is already cached or within retry backoff.
     * Returns true only when stored prayer noon actually changed.
     */
    fun refreshFromAviny(store: GuardStore): Boolean {
        val today = nowInTehran().toLocalDate()
        val todayKey = today.toString()
        if (store.prayerDay == todayKey && store.prayerSource == SOURCE_AVINY && store.prayerNoonSeconds > 0L) {
            return false
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val previousAttempt = lastAttemptElapsedMs.get()
        if (previousAttempt != 0L && nowElapsed - previousAttempt < RETRY_BACKOFF_MS) {
            return false
        }
        lastAttemptElapsedMs.set(nowElapsed)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return false
            val text = readBoundedText(conn)
            val root = JSONObject(text)
            val body = root.optJSONObject("Data") ?: root.optJSONObject("data") ?: root
            val raw = listOf("Noon", "noon", "AzanZohr", "azanZohr")
                .firstNotNullOfOrNull { body.optString(it).takeIf { s -> s.isNotBlank() } }
                ?: return false
            val time = LocalTime.parse(normalizeTime(raw))
            val proposed = today.atTime(time).atZone(zone).toEpochSecond()
            val approx = estimatedNoon(today)
            if (abs(proposed - approx) > MAX_API_DRIFT_SECONDS) {
                Log.w(TAG, "API 892 noon differs from Tehran estimate; ignored")
                return false
            }
            // Do not allow a delayed network reply to overwrite another day's time.
            if (nowInTehran().toLocalDate() != today) return false
            val changed = store.prayerDay != todayKey ||
                store.prayerNoonSeconds != proposed ||
                store.prayerSource != SOURCE_AVINY
            if (changed) {
                store.savePrayerTime(todayKey, proposed, SOURCE_AVINY)
            }
            return changed
        } catch (e: Exception) {
            Log.w(TAG, "Prayer API unavailable; using offline estimate", e)
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBoundedText(conn: HttpURLConnection): String {
        val sb = StringBuilder()
        val buf = CharArray(2048)
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            while (sb.length < MAX_RESPONSE_CHARS) {
                val read = reader.read(buf, 0, minOf(buf.size, MAX_RESPONSE_CHARS - sb.length))
                if (read < 0) break
                sb.append(buf, 0, read)
            }
        }
        return sb.toString()
    }

    private fun normalizeTime(raw: String): String {
        val match = TIME_REGEX.find(raw) ?: error("Invalid prayer time: $raw")
        return String.format(
            Locale.US,
            "%02d:%02d:%02d",
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].ifBlank { "0" }.toInt()
        )
    }
}