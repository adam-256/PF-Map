package com.pfmap.app.trip

import kotlinx.serialization.Serializable
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A point on the map. */
@Serializable
data class LatLng(val lat: Double, val lng: Double)

object Geo {
    private const val EARTH_MILES = 3958.8

    /** Great-circle distance in miles. */
    fun miles(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).let { it * it }
        return 2 * EARTH_MILES * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun miles(a: LatLng, b: LatLng) = miles(a.lat, a.lng, b.lat, b.lng)

    /** Decodes a Google/OSRM encoded polyline (precision 5). */
    fun decodePolyline(encoded: String, precision: Int = 5): List<LatLng> {
        val factor = Math.pow(10.0, precision.toDouble())
        val out = ArrayList<LatLng>(encoded.length / 4)
        var index = 0
        var lat = 0L
        var lng = 0L
        while (index < encoded.length) {
            for (axis in 0..1) {
                var shift = 0
                var result = 0L
                while (true) {
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1f).toLong() shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                val delta = if (result and 1L != 0L) (result shr 1).inv() else result shr 1
                if (axis == 0) lat += delta else lng += delta
            }
            out += LatLng(lat / factor, lng / factor)
        }
        return out
    }

    /** Drops points closer than [minMiles] to the previous kept point (cheap display simplification). */
    fun thin(points: List<LatLng>, minMiles: Double): List<LatLng> {
        if (points.size < 3) return points
        val out = ArrayList<LatLng>(points.size / 2)
        out += points.first()
        for (i in 1 until points.size - 1) {
            if (miles(out.last(), points[i]) >= minMiles) out += points[i]
        }
        out += points.last()
        return out
    }
}
