package com.pfmap.app.trip

import kotlinx.serialization.Serializable
import kotlin.math.exp

/** One routed point-to-point drive. */
@Serializable
data class RouteEntry(val minutes: Double, val miles: Double, val poly: String = "", val estMinutes: Double = 0.0)

/**
 * Known router results, keyed by rounded coordinates so any node type (camp, club, stop) shares them.
 * Driving times are close to symmetric, so a miss in one direction falls back to the reverse.
 */
class RouteCache(initial: Map<String, RouteEntry> = emptyMap()) {
    private val map = LinkedHashMap<String, RouteEntry>(initial)

    @Synchronized fun get(a: LatLng, b: LatLng): RouteEntry? {
        if (map.isEmpty()) return null
        return map[key(a, b)] ?: map[key(b, a)]
    }

    @Synchronized fun put(a: LatLng, b: LatLng, e: RouteEntry) {
        map[key(a, b)] = e
        while (map.size > MAX) map.remove(map.keys.first())
    }

    /** The routed line from [a] to [b], reversing a stored b->a route if needed. */
    @Synchronized fun line(a: LatLng, b: LatLng): List<LatLng>? {
        map[key(a, b)]?.poly?.takeIf { it.isNotEmpty() }?.let { return Geo.decodePolyline(it) }
        map[key(b, a)]?.poly?.takeIf { it.isNotEmpty() }?.let { return Geo.decodePolyline(it).reversed() }
        return null
    }

    @Synchronized fun snapshot(): Map<String, RouteEntry> = LinkedHashMap(map)

    @Synchronized fun entries(): List<Pair<String, RouteEntry>> = map.entries.map { it.key to it.value }

    val size: Int @Synchronized get() = map.size

    companion object {
        const val MAX = 6000
        fun pointKey(p: LatLng): String = StringBuilder(24).also { fixed4(p.lat, it); it.append(','); fixed4(p.lng, it) }.toString()

        /** Same text as "%.4f" (half-up), without String.format's cost in the planner's inner loops. */
        private fun fixed4(v: Double, sb: StringBuilder) {
            val scaled = java.math.BigDecimal(v).setScale(4, java.math.RoundingMode.HALF_UP).unscaledValue().toLong()
            val neg = scaled < 0
            val a = kotlin.math.abs(scaled)
            if (neg) sb.append('-')
            sb.append(a / 10000).append('.')
            val frac = (a % 10000).toString()
            repeat(4 - frac.length) { sb.append('0') }
            sb.append(frac)
        }
        fun key(a: LatLng, b: LatLng) = pointKey(a) + ">" + pointKey(b)
        fun parsePoint(s: String): LatLng? = s.split(',').takeIf { it.size == 2 }?.let { (a, b) ->
            val lat = a.toDoubleOrNull() ?: return null
            val lng = b.toDoubleOrNull() ?: return null
            LatLng(lat, lng)
        }
    }
}

/**
 * Drive-time model: router results when known, otherwise a distance-based estimate calibrated
 * against every router result seen so far.
 */
class DriveTimes(val cache: RouteCache = RouteCache()) {
    /** Multiplier on raw estimates, learned from router results (median actual / estimate). */
    @Volatile var factor: Double = 1.0
        private set

    fun known(a: LatLng, b: LatLng): RouteEntry? = cache.get(a, b)

    /** Router minutes if known, else the calibrated estimate. Unpadded. */
    fun minutes(a: LatLng, b: LatLng, campEnds: Int): Double =
        cache.get(a, b)?.minutes ?: estimate(Geo.miles(a, b), campEnds)

    fun miles(a: LatLng, b: LatLng): Double = cache.get(a, b)?.miles ?: roadMiles(Geo.miles(a, b))

    /** Calibrated estimate from straight-line miles, leaning long so unverified days keep some slack. */
    fun estimate(crowMiles: Double, campEnds: Int): Double = rawEstimate(crowMiles, campEnds) * factor * UNKNOWN_MARGIN

    /** Largest straight-line distance that could still be driven within [minutes] (for pruning). */
    fun maxCrowMiles(minutes: Double): Double = minutes / 60.0 * 75.0 / (factor.coerceAtLeast(0.6))

    fun recalibrate() {
        val ratios = cache.entries().mapNotNull { (_, e) ->
            if (e.estMinutes > 20 && e.minutes > 0) e.minutes / e.estMinutes else null
        }.sorted()
        if (ratios.size >= 5) factor = ratios[ratios.size / 2].coerceIn(0.7, 1.6)
    }

    /** Record a router result together with the raw estimate it replaces (for calibration). */
    fun record(a: LatLng, b: LatLng, minutes: Double, miles: Double, poly: String, campEnds: Int) {
        cache.put(a, b, RouteEntry(minutes, miles, poly, rawEstimate(Geo.miles(a, b), campEnds)))
    }

    companion object {
        /** Estimates are scaled up this much until the router confirms them. */
        const val UNKNOWN_MARGIN = 1.08

        /** Extra minutes for each end of a drive that is a camp (forest roads, finding the spot). */
        const val CAMP_ACCESS_MIN = 6.0

        fun roadMiles(crow: Double): Double = crow * (1.2 + 0.22 * exp(-crow / 15.0))

        /** Typical U.S. driving: slow for short hops on local roads, interstate pace for long ones. */
        fun rawEstimate(crow: Double, campEnds: Int): Double {
            val road = roadMiles(crow)
            val mph = 28.0 + 34.0 * (1 - exp(-road / 45.0))
            return road / mph * 60.0 + campEnds * CAMP_ACCESS_MIN
        }
    }
}
