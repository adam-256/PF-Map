package com.pfmap.app.wander

import com.pfmap.app.data.Http
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.TripJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** One day of forecast at a place, plus the rain of the days before it (what fungi respond to). */
@Serializable
data class DayWeather(
    val date: String,
    val tMinC: Double,
    val tMaxC: Double,
    val precipMm: Double,
    val precipChance: Int? = null,
    val cloudPct: Int? = null,
    val windKmh: Double = 0.0,
    val code: Int = 0,
    /** Rain over the three days before [date]. */
    val rainBeforeMm: Double = 0.0,
) {
    /** For macro work: overcast is soft light, recent rain wakes fungi and turns moss vivid. */
    val macro: String
        get() = when {
            tMaxC < 2 -> "frozen: frost on moss and lichen can be lovely; fungi are done"
            rainBeforeMm >= 8 && tMinC > 3 -> "fungi likely after ${rainBeforeMm.roundToInt()} mm of rain; moss at its greenest"
            rainBeforeMm >= 3 -> "damp: moss and lichen vivid"
            (cloudPct ?: 50) >= 70 -> "overcast: soft, even light for macro"
            else -> "dry and bright: work in shade or early"
        }

    fun describe(): String = buildString {
        append("Forecast ${tMinC.roundToInt()}–${tMaxC.roundToInt()}°C")
        cloudPct?.let { append(", $it% cloud") }
        if (precipMm >= 0.5) append(", ${"%.1f".format(Locale.US, precipMm)} mm" + (precipChance?.let { " ($it%)" } ?: ""))
        if (windKmh >= 30) append(", wind to ${windKmh.roundToInt()} km/h")
        append(" · macro: $macro")
    }
}

/** Open-Meteo (free, no key). Up to 16 days ahead; nothing for dates beyond that. */
class OpenMeteo(private val baseUrl: String = "https://api.open-meteo.com/v1/forecast") {
    private val cache = ConcurrentHashMap<String, Pair<Long, Map<String, DayWeather>>>()

    fun day(p: LatLng, date: String): DayWeather? = runCatching { days(p)[date] }.getOrNull()

    fun days(p: LatLng): Map<String, DayWeather> {
        val key = "%.1f,%.1f".format(Locale.US, p.lat, p.lng)
        cache[key]?.let { (at, v) -> if (System.currentTimeMillis() - at < 3_600_000L) return v }
        val url = "$baseUrl?latitude=${"%.3f".format(Locale.US, p.lat)}&longitude=${"%.3f".format(Locale.US, p.lng)}" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max,cloud_cover_mean,wind_speed_10m_max,weather_code" +
            "&past_days=3&forecast_days=16&timezone=auto"
        val daily = TripJson.parseToJsonElement(Http.get(url, timeoutMs = 15_000)).jsonObject["daily"]!!.jsonObject
        fun arr(k: String) = (daily[k] as? JsonArray).orEmpty()
        val time = arr("time").map { (it as JsonPrimitive).content }
        fun d(k: String, i: Int) = (arr(k).getOrNull(i) as? JsonPrimitive)?.doubleOrNull
        fun n(k: String, i: Int) = (arr(k).getOrNull(i) as? JsonPrimitive)?.intOrNull
        val out = LinkedHashMap<String, DayWeather>()
        for (i in time.indices) {
            val before = (1..3).sumOf { k -> if (i - k >= 0) d("precipitation_sum", i - k) ?: 0.0 else 0.0 }
            out[time[i]] = DayWeather(
                date = time[i], tMinC = d("temperature_2m_min", i) ?: continue, tMaxC = d("temperature_2m_max", i) ?: continue,
                precipMm = d("precipitation_sum", i) ?: 0.0, precipChance = n("precipitation_probability_max", i),
                cloudPct = d("cloud_cover_mean", i)?.roundToInt(), windKmh = d("wind_speed_10m_max", i) ?: 0.0,
                code = n("weather_code", i) ?: 0, rainBeforeMm = before,
            )
        }
        cache[key] = System.currentTimeMillis() to out
        return out
    }
}
