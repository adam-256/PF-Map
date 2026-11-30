package com.pfmap.app.wander

import com.pfmap.app.trip.Dates
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** A stretch of a day in local clock minutes (0 = midnight). */
@Serializable
data class Window(val start: Int, val end: Int) {
    val minutes: Int get() = end - start
    override fun toString() = "${Clock.fmt(start)}–${Clock.fmt(end)}"
}

/**
 * The light of one day at one place, in local clock minutes. Golden hour is the sun between 4° below
 * and 6° above the horizon, blue hour between 6° and 4° below: the windows photographers plan around.
 */
@Serializable
data class SunDay(
    val date: String,
    val timeZone: String,
    val sunrise: Int,
    val sunset: Int,
    val solarNoon: Int,
    val civilDawn: Int,
    val civilDusk: Int,
    val blueMorning: Window,
    val goldenMorning: Window,
    val goldenEvening: Window,
    val blueEvening: Window,
) {
    val daylight: Int get() = sunset - sunrise
    fun describe(): String = "Sunrise ${Clock.fmt(sunrise)}, sunset ${Clock.fmt(sunset)} · golden hour $goldenMorning and $goldenEvening"
}

object Clock {
    fun fmt(min: Int): String {
        val m = ((min % 1440) + 1440) % 1440
        return "%02d:%02d".format(m / 60, m % 60)
    }

    /** "17:30" -> 1050; null if unparseable. */
    fun parse(s: String): Int? {
        val p = s.trim().split(':')
        if (p.size != 2) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        return if (h in 0..24 && m in 0..59) h * 60 + m else null
    }
}

/**
 * Solar position from the NOAA spreadsheet equations (good to about a minute in the contiguous US).
 * Everything is computed from an instant: no java.time, so it runs on old Android too.
 */
object Sun {
    private const val RAD = PI / 180

    /**
     * Sun altitude in degrees above the horizon (no refraction) at [epochMillis] UTC.
     *
     * The chain: the instant -> Julian centuries since 2000 (T) -> where the Earth is on its orbit
     * (mean longitude L0, mean anomaly M) -> the sun's apparent longitude -> its declination (how far
     * north of the equator it stands) and the equation of time (how far sundials run ahead of clocks)
     * -> the hour angle (how far the sun is from due south at this longitude) -> altitude.
     */
    fun altitude(epochMillis: Long, lat: Double, lng: Double): Double {
        val (decl, eot) = declinationAndEot(epochMillis)
        val utcMin = Math.floorMod(epochMillis, 86_400_000L) / 60_000.0
        // True solar time: clock time corrected by the equation of time and 4 minutes per degree of longitude.
        val tst = utcMin + eot + 4 * lng
        val ha = (tst / 4 - 180) * RAD
        val phi = lat * RAD
        val cosZ = sin(phi) * sin(decl) + cos(phi) * cos(decl) * cos(ha)
        return 90 - acos(cosZ.coerceIn(-1.0, 1.0)) / RAD
    }

    /** (declination in radians, equation of time in minutes). */
    private fun declinationAndEot(epochMillis: Long): Pair<Double, Double> {
        val jd = epochMillis / 86_400_000.0 + 2440587.5
        val t = (jd - 2451545.0) / 36525.0
        val l0 = ((280.46646 + t * (36000.76983 + t * 0.0003032)) % 360 + 360) % 360
        val m = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val e = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)
        val c = sin(m * RAD) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2 * m * RAD) * (0.019993 - 0.000101 * t) + sin(3 * m * RAD) * 0.000289
        val omega = 125.04 - 1934.136 * t
        val lambda = l0 + c - 0.00569 - 0.00478 * sin(omega * RAD)
        val eps0 = 23 + (26 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60) / 60
        val eps = eps0 + 0.00256 * cos(omega * RAD)
        val decl = asin(sin(eps * RAD) * sin(lambda * RAD))
        val y = tan(eps * RAD / 2).let { it * it }
        val eot = 4 / RAD * (y * sin(2 * l0 * RAD) - 2 * e * sin(m * RAD) + 4 * e * y * sin(m * RAD) * cos(2 * l0 * RAD) -
            0.5 * y * y * sin(4 * l0 * RAD) - 1.25 * e * e * sin(2 * m * RAD))
        return decl to eot
    }

    /** The light at [lat],[lng] on local [date] in [timeZone] (an IANA name). */
    fun day(date: String, lat: Double, lng: Double, timeZone: String): SunDay {
        val midnightUtc = Dates.epochMillis(date)
        // Offset at local noon, so a DST change at 2 am doesn't shift the whole day.
        val offset = Zones.offsetMinutes(timeZone, midnightUtc + 12 * 3_600_000L)
        val localMidnight = midnightUtc - offset * 60_000L
        val alt = DoubleArray(1442) { altitude(localMidnight + it * 60_000L, lat, lng) }

        // Local minute at which altitude crosses [deg], rising (morning) or setting (evening), interpolated.
        fun crossing(deg: Double, rising: Boolean): Int {
            val noon = (0..1440).maxBy { alt[it] }
            val range = if (rising) (0 until noon) else (noon until 1441)
            for (i in range) {
                val a = alt[i]
                val b = alt[i + 1]
                val hit = if (rising) a < deg && b >= deg else a >= deg && b < deg
                if (hit) return i + Math.round((deg - a) / (b - a)).toInt().coerceIn(0, 1)
            }
            // Polar day/night: clamp to the ends of the day.
            return if (alt[noon] < deg) noon else if (rising) 0 else 1440
        }
        val noon = (0..1440).maxBy { alt[it] }
        val rise = crossing(-0.833, true)
        val set = crossing(-0.833, false)
        val dawn = crossing(-6.0, true)
        val dusk = crossing(-6.0, false)
        val gm0 = crossing(-4.0, true)
        val gm1 = crossing(6.0, true)
        val ge0 = crossing(6.0, false)
        val ge1 = crossing(-4.0, false)
        return SunDay(
            date = date, timeZone = timeZone, sunrise = rise, sunset = set, solarNoon = noon,
            civilDawn = dawn, civilDusk = dusk,
            blueMorning = Window(dawn, gm0), goldenMorning = Window(gm0, gm1),
            goldenEvening = Window(ge0, ge1), blueEvening = Window(ge1, dusk),
        )
    }
}
