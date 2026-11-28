package com.pfmap.app.trip

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.abs

internal val TripJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

/** Drives along a chain of points: one result per consecutive pair. */
interface Router {
    /** Returns (minutes, miles, encoded polyline) for each consecutive pair of [points]. */
    fun route(points: List<LatLng>): List<RouteEntry>
}

/**
 * The public OSRM demo server (OpenStreetMap data, no key). Its policy asks for light use - at most
 * one request a second - so the app batches a whole chain of waypoints into each request and only
 * asks for drives it hasn't cached.
 */
class OsrmRouter(
    private val base: String = "https://router.project-osrm.org",
    private val userAgent: String = "PF-Map-Android/1.0 (trip planner)",
) : Router {
    private var lastCall = 0L

    @Serializable private data class OLeg(val duration: Double = 0.0, val distance: Double = 0.0)
    @Serializable private data class ORoute(val legs: List<OLeg> = emptyList(), val geometry: String = "")
    @Serializable private data class OResp(val code: String = "", val message: String = "", val routes: List<ORoute> = emptyList())

    override fun route(points: List<LatLng>): List<RouteEntry> {
        require(points.size >= 2)
        val out = ArrayList<RouteEntry>()
        // Chunks share their boundary point so every consecutive pair is covered.
        var i = 0
        while (i < points.size - 1) {
            val chunk = points.subList(i, minOf(points.size, i + MAX_POINTS))
            out += routeChunk(chunk)
            i += chunk.size - 1
        }
        return out
    }

    private fun routeChunk(points: List<LatLng>): List<RouteEntry> {
        val coords = points.joinToString(";") { String.format(Locale.US, "%.5f,%.5f", it.lng, it.lat) }
        val url = "$base/route/v1/driving/$coords?overview=full&geometries=polyline&steps=false&continue_straight=false"
        val wait = 1100 - (System.currentTimeMillis() - lastCall)
        if (wait > 0) Thread.sleep(wait)
        lastCall = System.currentTimeMillis()
        val body = get(url)
        val resp = TripJson.decodeFromString(OResp.serializer(), body)
        if (resp.code != "Ok" || resp.routes.isEmpty()) throw IOException("Router: ${resp.code} ${resp.message}".trim())
        val r = resp.routes[0]
        val line = Geo.decodePolyline(r.geometry)
        val pieces = splitByDistance(line, r.legs.map { it.distance / 1609.344 })
        return r.legs.mapIndexed { k, leg ->
            RouteEntry(leg.duration / 60.0, leg.distance / 1609.344, encodePolyline(Geo.thin(pieces[k], 0.05)))
        }
    }

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("User-Agent", userAgent)
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && !text.contains("\"code\"")) throw IOException("Router HTTP $code")
            return text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val MAX_POINTS = 40

        /** Cuts a route line into pieces whose lengths match each leg's reported distance. */
        fun splitByDistance(line: List<LatLng>, legMiles: List<Double>): List<List<LatLng>> {
            if (legMiles.size == 1) return listOf(line)
            val cum = DoubleArray(line.size)
            for (i in 1 until line.size) cum[i] = cum[i - 1] + Geo.miles(line[i - 1], line[i])
            val scale = if (legMiles.sum() > 0) cum.last() / legMiles.sum() else 1.0
            val out = ArrayList<List<LatLng>>()
            var startIdx = 0
            var target = 0.0
            for ((k, mi) in legMiles.withIndex()) {
                target += mi * scale
                val endIdx = if (k == legMiles.lastIndex) line.lastIndex else {
                    var j = startIdx
                    while (j < line.lastIndex && cum[j] < target) j++
                    if (j > startIdx && abs(cum[j - 1] - target) < abs(cum[j] - target)) j - 1 else j
                }
                out += line.subList(startIdx, maxOf(endIdx, startIdx) + 1)
                startIdx = maxOf(endIdx, startIdx)
            }
            return out
        }

        fun encodePolyline(points: List<LatLng>): String {
            val sb = StringBuilder()
            var pLat = 0L
            var pLng = 0L
            for (p in points) {
                val lat = Math.round(p.lat * 1e5)
                val lng = Math.round(p.lng * 1e5)
                enc(lat - pLat, sb); enc(lng - pLng, sb)
                pLat = lat; pLng = lng
            }
            return sb.toString()
        }

        private fun enc(v0: Long, sb: StringBuilder) {
            var v = if (v0 < 0) (v0 shl 1).inv() else v0 shl 1
            while (v >= 0x20) {
                sb.append(((0x20 or (v and 0x1f).toInt()) + 63).toChar())
                v = v shr 5
            }
            sb.append((v + 63).toInt().toChar())
        }
    }
}

/**
 * Plans with estimates, checks the plan's drives with the router, feeds the real times back
 * (exact pairs plus a recalibrated estimate for everything else) and re-plans, until the plan
 * stops changing or every drive in it is verified.
 */
class TripRefiner(private val planner: Planner, private val times: DriveTimes, private val router: Router?) {

    fun interface Progress {
        fun update(message: String)
    }

    fun planAndVerify(trip: Trip, progress: Progress = Progress { }, rounds: Int = 6): Plan {
        progress.update("Planning…")
        var plan = planner.plan(trip)
        if (router == null) return plan
        var lastError: String? = null
        for (round in 1..rounds) {
            val missing = plan.days.flatMap { it.legs }.filter { !it.verified }
            if (missing.isEmpty()) break
            progress.update("Checking real drive times (${missing.size} drives)…")
            val ok = runCatching { verify(plan) }.onFailure { lastError = it.message }.isSuccess
            if (!ok) break
            times.recalibrate()
            progress.update("Re-planning with real drive times…")
            val next = planner.plan(trip)
            val same = next.days.map { it.campId to it.gymId } == plan.days.map { it.campId to it.gymId }
            plan = next
            if (same && round > 1) break
        }
        if (plan.estimatedLegs > 0 && lastError == null) {
            // The last re-plan introduced a few new drives: route them and keep the same choices.
            runCatching { verify(plan) }.onFailure { lastError = it.message }
            plan = planner.recheck(trip, plan)
        }
        return if (lastError != null && plan.estimatedLegs > 0) {
            plan.copy(problems = plan.problems.map {
                if (it.fix?.kind == FixKind.RETRY_ROUTING) it.copy(message = "${plan.estimatedLegs} drive times are estimates (router unavailable: ${lastError}).") else it
            })
        } else plan
    }

    /** Routes every unverified drive of [plan], batching consecutive ones into chains. */
    fun verify(plan: Plan) {
        val r = router ?: return
        // The whole trip is one chain: start -> gym -> [visit] -> camp -> gym -> ...
        val chain = ArrayList<LatLng>()
        val camps = ArrayList<Int>() // camp-ness per point (for calibration)
        for (d in plan.days) for ((k, leg) in d.legs.withIndex()) {
            if (chain.isEmpty() || chain.last() != leg.from) { chain += leg.from; camps += 0 }
            chain += leg.to
            camps += if (k == d.legs.lastIndex && d.campId != null) 1 else 0
        }
        // Only route runs of the chain that contain unknown pairs.
        val unknown = BooleanArray(chain.size - 1) { times.known(chain[it], chain[it + 1]) == null && chain[it] != chain[it + 1] }
        var i = 0
        while (i < unknown.size) {
            if (!unknown[i]) { i++; continue }
            var j = i
            while (j < unknown.size && (unknown[j] || (j + 1 < unknown.size && unknown[j + 1]))) j++
            val run = chain.subList(i, j + 1)
            val res = r.route(run)
            for (k in res.indices) {
                val a = run[k]
                val b = run[k + 1]
                if (a == b) continue
                val campEnds = camps[i + k] + camps[i + k + 1]
                times.record(a, b, res[k].minutes, res[k].miles, res[k].poly, campEnds)
            }
            i = j + 1
        }
    }
}
