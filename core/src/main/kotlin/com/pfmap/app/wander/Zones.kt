package com.pfmap.app.wander

import com.pfmap.app.data.Club
import com.pfmap.app.trip.Dates
import java.util.TimeZone
import kotlin.math.cos

/**
 * Time zones without a boundary database: the state or province of the nearest club, with the few
 * states split between zones cut along an approximate meridian. Right for nearly every place a road
 * trip sleeps; within a few miles of a zone line it can be an hour off, which the itinerary says.
 */
object Zones {
    private val BY_STATE: Map<String, String> = buildMap {
        val east = "America/New_York"; val central = "America/Chicago"; val mountain = "America/Denver"; val pacific = "America/Los_Angeles"
        listOf("CT", "DE", "DC", "FL", "GA", "IN", "KY", "ME", "MD", "MA", "MI", "NH", "NJ", "NY", "NC", "OH", "PA", "RI", "SC", "TN", "VT", "VA", "WV")
            .forEach { put(it, east) }
        listOf("AL", "AR", "IL", "IA", "KS", "LA", "MN", "MS", "MO", "NE", "ND", "OK", "SD", "TX", "WI").forEach { put(it, central) }
        listOf("CO", "ID", "MT", "NM", "UT", "WY").forEach { put(it, mountain) }
        listOf("CA", "NV", "OR", "WA").forEach { put(it, pacific) }
        put("AZ", "America/Phoenix"); put("AK", "America/Anchorage"); put("HI", "Pacific/Honolulu"); put("PR", "America/Puerto_Rico")
        put("ON", "America/Toronto"); put("QC", "America/Toronto"); put("NS", "America/Halifax"); put("NB", "America/Halifax")
        put("PE", "America/Halifax"); put("NL", "America/St_Johns"); put("MB", "America/Winnipeg"); put("SK", "America/Regina")
        put("AB", "America/Edmonton"); put("BC", "America/Vancouver")
    }

    /** IANA zone for a point in [state] (two-letter code). */
    fun forState(state: String, lat: Double, lng: Double): String? {
        val s = state.trim().uppercase()
        val c = "America/Chicago"; val e = "America/New_York"; val m = "America/Denver"
        return when (s) {
            "FL" -> if (lng < -85.0) c else e
            "IN" -> if (lng < -86.95 && (lat > 41.0 || lat < 38.6)) c else e
            "KY" -> if (lng < -85.85) c else e
            "TN" -> if (lng < -84.95) c else e
            "MI" -> if (lng < -87.6 && lat > 45.5) c else e
            "KS" -> if (lng < -101.45) m else c
            "NE" -> if (lng < -101.0) m else c
            "SD" -> if (lng < -100.5) m else c
            "ND" -> if (lng < -101.0 && lat < 47.3) m else c
            "TX" -> if (lng < -104.9) m else c
            "ID" -> if (lat > 45.6) "America/Los_Angeles" else m
            "OR" -> if (lng > -117.6 && lat < 44.4) m else "America/Los_Angeles"
            "ON" -> if (lng < -90.0) "America/Winnipeg" else "America/Toronto"
            else -> BY_STATE[s]
        }
    }

    /** Zone at a point, from the nearest club's state; falls back to a longitude band. */
    fun at(lat: Double, lng: Double, clubs: List<Club>): String {
        var best: Club? = null
        var bestD = Double.MAX_VALUE
        val k = cos(Math.toRadians(lat))
        for (c in clubs) {
            if (c.state.isBlank()) continue
            val dx = (c.lng - lng) * k
            val dy = c.lat - lat
            val d = dx * dx + dy * dy
            if (d < bestD) { bestD = d; best = c }
        }
        return best?.let { forState(it.state, lat, lng) } ?: byLongitude(lng)
    }

    fun byLongitude(lng: Double): String = when {
        lng > -82.5 -> "America/New_York"
        lng > -101.0 -> "America/Chicago"
        lng > -114.5 -> "America/Denver"
        else -> "America/Los_Angeles"
    }

    /** Minutes ahead of UTC in [zone] at [epochMillis] (negative in the Americas), DST included. */
    fun offsetMinutes(zone: String, epochMillis: Long): Int = TimeZone.getTimeZone(zone).getOffset(epochMillis) / 60_000

    /** UTC instant of local [date] at [minuteOfDay] in [zone]. */
    fun toUtcMillis(date: String, minuteOfDay: Int, zone: String): Long {
        val naive = Dates.epochMillis(date) + minuteOfDay * 60_000L
        // Two passes settle the offset across a DST change.
        var off = offsetMinutes(zone, naive)
        off = offsetMinutes(zone, naive - off * 60_000L)
        return naive - off * 60_000L
    }

    /** Short label such as "EST" / "MDT" for display. */
    fun abbreviation(zone: String, epochMillis: Long): String {
        val tz = TimeZone.getTimeZone(zone)
        return tz.getDisplayName(tz.inDaylightTime(java.util.Date(epochMillis)), TimeZone.SHORT, java.util.Locale.US)
    }
}
