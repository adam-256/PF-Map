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
    /** Router minutes ≈ [scale] × distance-based drive time + [accessMin] per camp end; fitted to router results. */
    @Volatile var scale: Double = 1.0
        private set
    @Volatile var accessMin: Double = CAMP_ACCESS_MIN
        private set

    /** Shown in logs and tests. */
    val factor: Double get() = scale

    fun known(a: LatLng, b: LatLng): RouteEntry? = cache.get(a, b)

    /** Router minutes if known, else the calibrated estimate. Unpadded. */
    fun minutes(a: LatLng, b: LatLng, campEnds: Int): Double =
        cache.get(a, b)?.minutes ?: estimate(Geo.miles(a, b), campEnds)

    fun miles(a: LatLng, b: LatLng): Double = cache.get(a, b)?.miles ?: roadMiles(Geo.miles(a, b))

    /** Calibrated estimate from straight-line miles, leaning long so unverified days keep some slack. */
    fun estimate(crowMiles: Double, campEnds: Int): Double = estimateFromDrive(rawEstimate(crowMiles, 0), campEnds)

    /** Same, from an already computed uncalibrated drive time (the planner's lookup table). */
    fun estimateFromDrive(rawDrive: Double, campEnds: Int): Double = (rawDrive * scale + campEnds * accessMin) * UNKNOWN_MARGIN

    /** Largest straight-line distance that could still be driven within [minutes] (for pruning). */
    fun maxCrowMiles(minutes: Double): Double = minutes / 60.0 * 75.0 / scale.coerceAtLeast(0.6)

    /**
     * Least-squares fit of router time = scale × drive estimate + accessMin × camp ends, so slow
     * forest-road access at camps doesn't make every long highway drive look slower than it is.
     */
    fun recalibrate() {
        var s11 = 0.0; var s12 = 0.0; var s22 = 0.0; var t1 = 0.0; var t2 = 0.0; var n = 0
        for ((k, e) in cache.entries()) {
            if (e.estMinutes <= 3 || e.minutes <= 0) continue
            val a = RouteCache.parsePoint(k.substringBefore('>')) ?: continue
            val b = RouteCache.parsePoint(k.substringAfter('>')) ?: continue
            val drive = rawEstimate(Geo.miles(a, b), 0)
            val ends = Math.round((e.estMinutes - drive) / CAMP_ACCESS_MIN).toDouble().coerceIn(0.0, 2.0)
            s11 += drive * drive; s12 += drive * ends; s22 += ends * ends
            t1 += drive * e.minutes; t2 += ends * e.minutes; n++
        }
        if (n < 5) return
        val det = s11 * s22 - s12 * s12
        if (s22 < 1e-9 || kotlin.math.abs(det) < 1e-9) {
            scale = (t1 / s11).coerceIn(0.7, 1.8)
            return
        }
        scale = ((t1 * s22 - t2 * s12) / det).coerceIn(0.7, 1.8)
        accessMin = ((s11 * t2 - s12 * t1) / det).coerceIn(0.0, 45.0)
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
