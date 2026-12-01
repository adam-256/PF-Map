package com.pfmap.app.wander

import com.pfmap.app.data.Club
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.Geo
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.Leg
import com.pfmap.app.trip.LegMode
import com.pfmap.app.trip.Pace
import com.pfmap.app.trip.Plan
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Rules
import com.pfmap.app.trip.Stop
import com.pfmap.app.trip.Trip
import com.pfmap.app.trip.TripData
import kotlinx.serialization.Serializable
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// ---------------------------------------------------------------- output

@Serializable
data class Visit(
    val placeId: String,
    val name: String,
    val kind: String,
    val why: String,
    val lat: Double,
    val lng: Double,
    val minutes: Int,
    val mapUrl: String,
    val image: String = "",
)

@Serializable
data class CampRef(val id: String, val name: String, val lat: Double, val lng: Double, val source: String, val land: String = "", val note: String = "", val url: String = "")

@Serializable
data class GymRef(val id: String, val name: String, val address: String, val lat: Double, val lng: Double, val hours: String = "", val phone: String = "")

/** One timed calendar entry. Local times are for reading; the UTC millis are for calendars. */
@Serializable
data class Event(
    val date: String,
    val start: String,
    val end: String,
    val startUtc: Long,
    val endUtc: Long,
    /** outing, shower, work, drive, camp, break */
    val kind: String,
    val title: String,
    val place: String = "",
    val lat: Double? = null,
    val lng: Double? = null,
    val url: String = "",
    val notes: String = "",
)

@Serializable
data class WanderDay(
    val day: Int,
    val date: String,
    val weekday: String,
    val timeZone: String,
    /** travel, recreation, linger, final */
    val mode: String,
    val area: String,
    val sun: SunDay,
    val outings: List<Visit>,
    val gym: GymRef?,
    val showered: String,
    val workMin: Int,
    val driveMin: Int,
    val camp: CampRef?,
    val events: List<Event>,
    val notes: List<String>,
)

@Serializable
data class AreaSummary(val name: String, val lat: Double, val lng: Double, val score: Double, val goodPlaces: Int, val top: List<String>)

/** A region worth building a trip around: a cluster of good places with a camp and a club in reach. */
@Serializable
data class Opportunity(
    val name: String,
    val lat: Double,
    val lng: Double,
    /** What one full day there is worth for this taste. */
    val dayScore: Double,
    val goodPlaces: Int,
    val top: List<String>,
    val mustSees: List<String>,
    val driveMinFromStart: Int,
    val nearestGym: String,
    val gymMin: Int,
    val camps: Int,
)

@Serializable
data class Composition(
    val title: String,
    val summary: String,
    /** The choice made (e.g. which recreation block) and why. */
    val choice: String,
    /** Other options considered, one line each, so the person can pick differently. */
    val alternatives: List<String>,
    val days: List<WanderDay>,
    val problems: List<String>,
    val areas: List<AreaSummary>,
    /** The underlying trip, editable in the app or with plan_trip. */
    val trip: Trip,
    val sources: List<String>,
)

// ---------------------------------------------------------------- composer

/**
 * Intent -> route. The deterministic layer: every place, camp and club in the result came from a
 * catalog; the composer only chooses among them and times the day.
 *
 * 1. Rank places along the line of travel by taste, and cluster the good ones into morning areas.
 * 2. Choose where to wake each day (a dynamic program over days × areas), scoring the walks each
 *    morning can hold, keeping drives under the limit, visiting every must-see, and trying each
 *    allowed recreation block against moving on.
 * 3. Hand the area sequence to the trip planner, which picks legal camps and a club each morning.
 * 4. Time every day around daylight, the shower rule and the work hours.
 */
class Composer(
    private val data: TripData,
    private val times: DriveTimes,
    private val catalog: PlaceCatalog,
    private val weather: ((LatLng, String) -> DayWeather?)? = null,
    /** How to plan the trip: plain estimates by default; the agent passes a router-verified planner. */
    private val planWith: ((Trip) -> Plan)? = null,
) {
    private val pad = 1.10

    private class Area(
        val idx: Int,
        val center: LatLng,
        val name: String,
        /** Within ~15 km: one morning's reach. */
        val near: List<ScoredPlace>,
        /** Within ~35 km: a whole day's reach. */
        val wide: List<ScoredPlace>,
        val t: Double,
        val isStart: Boolean = false,
        val isEnd: Boolean = false,
    ) {
        val good: Int get() = wide.count { it.score >= 0.45 }
        /** Padded minutes from the best camp near the area to its nearest Planet Fitness: the morning drive to shower and work. */
        var gymMin: Double = 0.0
        /** Too far from a club for a work day; only worth it for whole recreation days. */
        val remote: Boolean get() = gymMin > remoteMin
        var remoteMin: Double = 999.0
        /** The club nearest the area's camps (the gateway town when the area is remote). */
        var gateway: Club? = null
    }

    /**
     * Padded minutes from the camps within reach of [c] to their nearest club, best camp first: what the
     * morning actually costs. Returns (minutes, that club).
     */
    private fun campGym(c: LatLng, intent: Intent): Pair<Double, Club?> {
        val campMiles = times.maxCrowMiles(intent.campRadiusMin * 1.1)
        val rules = intent.campRules()
        val gyms = data.gyms.filter { Geo.miles(c.lat, c.lng, it.lat, it.lng) <= campMiles + 60 }
        if (gyms.isEmpty()) return 999.0 to null
        var best = 999.0
        var bestGym: Club? = null
        for (camp in data.camps) {
            if (!com.pfmap.app.trip.CampFacts.allowed(camp, rules) || Geo.miles(c, camp.pos) > campMiles) continue
            // The planner only uses camps within the radius by drive time, not as the crow flies.
            if (times.minutes(c, camp.pos, 1) * pad > intent.campRadiusMin) continue
            for (g in gyms.sortedBy { Geo.miles(camp.lat, camp.lng, it.lat, it.lng) }.take(3)) {
                val m = times.minutes(camp.pos, LatLng(g.lat, g.lng), 1) * pad
                if (m < best) { best = m; bestGym = g }
            }
        }
        return best to bestGym
    }

    private fun gymMinutes(c: LatLng): Double =
        data.gyms.sortedBy { Geo.miles(c.lat, c.lng, it.lat, it.lng) }.take(4)
            .minOfOrNull { times.minutes(c, LatLng(it.lat, it.lng), 1) * pad } ?: 999.0

    private data class Option(
        val label: String,
        val recDays: Set<Int>,
        val block: RecBlock?,
        val runs: List<Pair<Int, Int>>, // (first day, area idx)
        val finalArea: Int,
        val value: Double,
        val missing: List<String>,
    )

    fun compose(intentIn: Intent): Composition {
        val intent = intentIn.copy(days = intentIn.days.coerceIn(1, 30))
        val problems = ArrayList<String>()
        val start = LatLng(intent.start.lat, intent.start.lng)
        val end = intent.end?.let { LatLng(it.lat, it.lng) } ?: syntheticEnd(start, intent)
        val endName = intent.end?.name ?: "${(Geo.miles(start, end)).roundToInt()} mi ${intent.heading.ifBlank { "on" }}"

        // ---- must-see places, so the corridor bends through them
        val avoid = intent.avoid.map { it.lowercase() }.toSet()
        val anchors = ArrayList<Place>()
        for (m in intent.mustSee) {
            val p = resolve(m, start, end) ?: run { problems += "Couldn't find \"$m\" in the places catalog; left it out."; null } ?: continue
            if (anchors.none { it.id == p.id }) anchors += p
        }
        val axis = listOf(start, end)
        val ordered = anchors.sortedBy { project(it.pos, axis).first }
        val path = listOf(start) + ordered.map { it.pos } + listOf(end)

        // ---- places along the way, ranked by taste
        val raw = try {
            catalog.along(path, intent.corridorKm)
        } catch (e: Exception) {
            problems += "Places lookup failed (${e.message}); planned without outings."
            emptyList()
        }
        val all = (raw + anchors).distinctBy { it.id }
            .filter { it.id.lowercase() !in avoid && it.name.lowercase() !in avoid }
        val ranked = Ranking.rank(all, intent.taste).filter { it.score >= 0.2 || anchors.any { a -> a.id == it.place.id } }
        if (ranked.isEmpty()) problems += "No places matching this taste along the way" +
            (if (raw.isEmpty()) " (the catalog has nothing here yet)." else ".")

        // ---- areas
        val areas = buildAreas(ranked.take(600), path, start, end, anchors, intent)
        val anchorArea = anchors.mapNotNull { a -> areas.firstOrNull { ar -> ar.near.any { it.place.id == a.id } }?.idx }.distinct()

        // ---- options: moving every day, and each recreation block that fits the dates
        // Each option (moving on, or a recreation block) gets the least relaxation of the drive limit that
        // fits every must-see; options are then compared with relaxation counted against them.
        data class Tried(val opt: Option, val slack: Double)
        val tried = ArrayList<Tried>()
        val labels = ArrayList<Triple<String, Set<Int>, RecBlock?>>()
        labels += Triple("Move on every day", emptySet(), null)
        for (b in intent.recBlocks) for (days in blockOccurrences(b, intent)) {
            labels += Triple("Recreation ${days.joinToString("–") { Weekdays.short(dateOf(intent, it)).lowercase().replaceFirstChar { c -> c.uppercase() } }}", days.toSet(), b)
        }
        val incomplete = ArrayList<Option>()
        for ((label, recSet, blk) in labels) {
            var got: Tried? = null
            for (sl in listOf(1.0, 1.3, 1.7, 2.5)) {
                slack = sl
                val o = solve(areas, intent, recSet, blk, anchorArea, label) ?: continue
                if (o.missing.isEmpty()) { got = Tried(o.copy(value = o.value - 2.0 * (sl - 1.0)), sl); break }
                if (sl == 2.5) incomplete += o
            }
            got?.let { tried += it }
        }
        val options = ArrayList<Option>(tried.map { it.opt })
        tried.maxByOrNull { it.opt.value }?.let { t ->
            if (t.slack > 1.0) problems += "Fitting everything in takes some days longer than ${Planner.fmtMin(intent.maxDriveMin)} of driving; a higher limit or another day would ease them."
        }
        if (options.isEmpty() && incomplete.isNotEmpty()) {
            options += incomplete
            incomplete.maxByOrNull { it.value }?.missing?.forEach { problems += "Couldn't fit $it into ${intent.days} days within the drive limit; add a day or raise the limit." }
        }
        slack = 1.0
        if (options.isEmpty()) {
            problems += "No drivable sequence of areas fits ${Planner.fmtMin(intent.maxDriveMin)}/day; planning a direct route."
        }
        val best = options.maxByOrNull { it.value }
        val alternatives = options.filter { it !== best }.sortedByDescending { it.value }
            .map { "${it.label}: score ${"%.2f".format(it.value)}" + (best?.let { b -> " (vs ${"%.2f".format(b.value)})" } ?: "") }

        // ---- the planner places camps and clubs
        val runs = best?.runs ?: listOf(1 to 0)
        val finalArea = best?.finalArea ?: areas.last().idx
        // The recreation block's showers: one evening shower on its last day, or, when the nearest club is
        // too far for that, the mornings around it, sleeping by the gateway club the night before.
        val block = best?.block
        val recArea = best?.recDays?.minOrNull()?.let { areas[morningAreas(runs, intent.days)[it - 1]] }
        var blockShower = block?.shower ?: ""
        if (block != null && recArea != null && blockShower == "evening_last_day" && recArea.gymMin > block.maxDetourMin) {
            blockShower = "mornings_around"
            problems += "The camps near ${recArea.name.removePrefix("around ")} are about ${Planner.fmtMin(recArea.gymMin.roundToInt())} from the nearest Planet Fitness, " +
                "more than ${block.maxDetourMin} min, so the recreation days shower ${Weekdays.long(dateOf(intent, best.recDays.min()))} morning" +
                " (sleeping near ${recArea.gateway?.city ?: "the club"} the night before) and the morning after the block, not on the last evening."
        }
        val gatewayDay = if (blockShower == "mornings_around") best?.recDays?.minOrNull() else null
        val trip = toTrip(intent, areas, runs, finalArea, start, end, endName, gatewayDay?.let { it to recArea!! })
        val plan = planWith?.invoke(trip) ?: Planner(data, times).plan(trip)
        plan.problems.forEach { p -> if (p.day <= intent.days) problems += (if (p.day > 0 && !p.message.startsWith("Day ")) "Day ${p.day}: " else "") + p.message }

        // ---- the days
        val recDays = best?.recDays.orEmpty()
        val mornings = morningAreas(runs, intent.days)
        val days = schedule(intent, areas, mornings, finalArea, recDays, best?.block, blockShower, plan, problems)

        val summary = buildString {
            append("${intent.title}: ${intent.days} days from ${intent.start.name} toward $endName, starting ${Weekdays.long(intent.startDate)} ${Dates.short(intent.startDate)}.\n")
            for (d in days) {
                append("Day ${d.day} ${d.weekday} ${Dates.short(d.date)} · ${d.mode} · ${d.area}")
                if (d.outings.isNotEmpty()) append(" · walks: ${d.outings.joinToString(", ") { it.name }}")
                if (d.workMin > 0) append(" · work ${Planner.fmtMin(d.workMin)}")
                append(" · drive ${Planner.fmtMin(d.driveMin)}")
                d.camp?.let { append(" · camp: ${it.name}") }
                append('\n')
            }
        }
        val choice = best?.let {
            if (it.block == null) {
                val blockAlt = options.filter { o -> o.block != null }.maxByOrNull { o -> o.value }
                when {
                    blockAlt != null -> "Moving on each day scored a little better than ${blockAlt.label.replace("Recreation", "taking")} off for recreation (${"%.2f".format(it.value)} vs ${"%.2f".format(blockAlt.value)}); ask for the block to see that version."
                    intent.recBlocks.isNotEmpty() -> "Moving on each day: no area along the way was rich enough to give up whole days to."
                    else -> "Moving on each day."
                }
            }
            else {
                val firstRec = it.recDays.min()
                val m = morningAreas(it.runs, intent.days)
                val where = areas.getOrNull(m.getOrElse(firstRec - 1) { 0 })?.name ?: "one area"
                "${it.label} $where: it has enough within reach to fill whole days, so those days go to wandering instead of moving on."
            }
        } ?: "No areas fit; this is a direct route."
        return Composition(
            title = intent.title, summary = summary.trim(), choice = choice, alternatives = alternatives,
            days = days, problems = problems.distinct(),
            areas = areas.filter { !it.isStart && !it.isEnd }.sortedByDescending { morningValue(it.near, 180, emptySet()) }.take(12).map { a ->
                AreaSummary(a.name, round(a.center.lat), round(a.center.lng), round(morningValue(a.near, 180, emptySet())), a.good, a.wide.take(6).map { it.place.name })
            },
            trip = trip,
            sources = listOfNotNull(catalog.about.ifBlank { null }, "Camps: USFS, BLM, OpenStreetMap", "Clubs: All the Places, Overture Maps, OpenStreetMap", "Sun: NOAA solar equations"),
        )
    }

    /**
     * Regions within [radiusKm] of [center], best first, for the broad stage of planning: where is the
     * richest cluster for this taste that also has a camp and a club in reach?
     */
    fun explore(center: NamedPoint, radiusKm: Double, taste: Taste, campRadiusMin: Int = 40, maxToGymMin: Int = 60, limit: Int = 12,
                filters: com.pfmap.app.trip.Rules = com.pfmap.app.trip.Rules()): List<Opportunity> {
        val c = LatLng(center.lat, center.lng)
        val intent = Intent(start = center, startDate = "2026-01-01", taste = taste, campRadiusMin = campRadiusMin, maxToGymMin = maxToGymMin,
            verifiedCampsOnly = filters.verifiedOnly, driveInOnly = filters.driveInOnly, vehicleOnly = filters.vehicleOnly, freeOnly = filters.freeOnly)
        val rules = intent.campRules()
        val ranked = Ranking.rank(catalog.along(listOf(c), radiusKm), taste).filter { it.score >= 0.2 }
        val areas = buildAreas(ranked.take(1500), listOf(c), c, c, emptyList(), intent).filter { !it.isStart }
        val campMiles = times.maxCrowMiles(campRadiusMin * 1.3)
        return areas.map { a ->
            val gym = data.gyms.minByOrNull { Geo.miles(a.center.lat, a.center.lng, it.lat, it.lng) }
            Opportunity(
                name = a.name, lat = round(a.center.lat), lng = round(a.center.lng),
                dayScore = round(value(picks(a.wide, 420, emptySet()))), goodPlaces = a.good,
                top = a.wide.take(6).map { it.place.name }, mustSees = a.wide.filter { it.mustSee }.take(4).map { it.place.name },
                driveMinFromStart = (times.minutes(c, a.center, 1) * pad).roundToInt(),
                nearestGym = gym?.let { "${it.name} (${it.city})" } ?: "",
                gymMin = gym?.let { (times.minutes(a.center, LatLng(it.lat, it.lng), 0) * pad).roundToInt() } ?: -1,
                camps = data.camps.count { com.pfmap.app.trip.CampFacts.allowed(it, rules) && Geo.miles(a.center, it.pos) <= campMiles },
            )
        }.sortedByDescending { it.dayScore }.take(limit)
    }

    // ---------------------------------------------------------------- places and areas

    private fun resolve(ref: String, start: LatLng, end: LatLng): Place? {
        if (ref.startsWith("osm:")) {
            catalog.along(listOf(start, end), 400.0).firstOrNull { it.id == ref }?.let { return it }
        }
        val mid = LatLng((start.lat + end.lat) / 2, (start.lng + end.lng) / 2)
        val radius = Geo.miles(start, end) * 1.609 / 2 + 250
        val hits = catalog.named(ref, mid, radius)
        return hits.maxByOrNull { it.fame * 10 - Geo.miles(mid, it.pos) / 50 + (if (PlaceBuilder.norm(it.name) == PlaceBuilder.norm(ref)) 100 else 0) }
    }

    private fun syntheticEnd(start: LatLng, intent: Intent): LatLng {
        val deg = headingDegrees(intent.heading) ?: 225.0
        // Wandering days with work in them make short hops: about 50 miles of progress a day.
        val miles = (intent.days * 50.0).coerceIn(50.0, 600.0)
        val r = miles / 3958.8
        val lat1 = Math.toRadians(start.lat)
        val lng1 = Math.toRadians(start.lng)
        val b = Math.toRadians(deg)
        val lat2 = Math.asin(sin(lat1) * cos(r) + cos(lat1) * sin(r) * cos(b))
        val lng2 = lng1 + atan2(sin(b) * sin(r) * cos(lat1), cos(r) - sin(lat1) * sin(lat2))
        return LatLng(Math.toDegrees(lat2), Math.toDegrees(lng2))
    }

    /** Fraction along [path] (0..1) and km off it. */
    private fun project(p: LatLng, path: List<LatLng>): Pair<Double, Double> {
        if (path.size < 2) return 0.0 to Geo.miles(p, path.first()) * 1.609
        val lens = (0 until path.size - 1).map { Geo.miles(path[it], path[it + 1]) }
        val total = lens.sum().coerceAtLeast(1e-6)
        var best = Double.MAX_VALUE
        var bestT = 0.0
        var acc = 0.0
        val k = cos(Math.toRadians(p.lat))
        for (i in lens.indices) {
            val a = path[i]; val b = path[i + 1]
            val ax = (b.lng - a.lng) * k; val ay = b.lat - a.lat
            val px = (p.lng - a.lng) * k; val py = p.lat - a.lat
            val len2 = ax * ax + ay * ay
            val u = if (len2 < 1e-12) 0.0 else ((px * ax + py * ay) / len2).coerceIn(0.0, 1.0)
            val q = LatLng(a.lat + (b.lat - a.lat) * u, a.lng + (b.lng - a.lng) * u)
            val d = Geo.miles(p, q)
            if (d < best) { best = d; bestT = (acc + lens[i] * u) / total }
            acc += lens[i]
        }
        return bestT to best * 1.609
    }

    private fun buildAreas(ranked: List<ScoredPlace>, path: List<LatLng>, start: LatLng, end: LatLng, anchors: List<Place>, intent: Intent): List<Area> {
        fun kmBetween(a: LatLng, b: LatLng) = Geo.miles(a, b) * 1.609
        val out = ArrayList<Area>()
        out += Area(0, start, "around ${intent.start.name}", ranked.filter { kmBetween(start, it.place.pos) <= 15 },
            ranked.filter { kmBetween(start, it.place.pos) <= 35 }, 0.0, isStart = true)
        val used = HashSet<String>()
        val seeds = anchors.mapNotNull { a -> ranked.firstOrNull { it.place.id == a.id } } + ranked
        for (s in seeds) {
            if (s.place.id in used) continue
            if (kmBetween(start, s.place.pos) <= 12) { used += s.place.id; continue }
            val members = ranked.filter { it.place.id !in used && kmBetween(s.place.pos, it.place.pos) <= 15 }
            if (members.isEmpty()) continue
            members.forEach { used += it.place.id }
            var wLat = 0.0; var wLng = 0.0; var w = 0.0
            for (m in members) { val ww = m.score + 0.05; wLat += m.place.lat * ww; wLng += m.place.lng * ww; w += ww }
            // Keep the centre close to the seed so a straggler doesn't drag it off into the woods.
            val c = LatLng((wLat / w + s.place.lat) / 2, (wLng / w + s.place.lng) / 2)
            val wide = ranked.filter { kmBetween(c, it.place.pos) <= 35 }
            if (!hasCampAndGym(c, intent)) continue
            out += Area(out.size, c, "around ${s.place.name}", members.sortedByDescending { it.score }, wide, project(c, path).first)
            if (out.size >= 60) break
        }
        // Waypoints every half day's drive, so the route keeps moving where there's little to see.
        val stepMiles = (intent.maxDriveMin * 0.35 / 60.0 * 45.0).coerceIn(20.0, 120.0)
        val lens = (0 until path.size - 1).map { Geo.miles(path[it], path[it + 1]) }
        val total = lens.sum()
        var along = stepMiles
        while (along < total - stepMiles * 0.5) {
            var acc = 0.0
            var i = 0
            while (i < lens.size - 1 && acc + lens[i] < along) { acc += lens[i]; i++ }
            val f = if (lens[i] > 0) (along - acc) / lens[i] else 0.0
            val p = LatLng(path[i].lat + (path[i + 1].lat - path[i].lat) * f, path[i].lng + (path[i + 1].lng - path[i].lng) * f)
            // Snap to the nearest club's town: there's work, a shower and usually camps around it.
            val town = data.gyms.minByOrNull { Geo.miles(p.lat, p.lng, it.lat, it.lng) }
            val snapped = town?.takeIf { Geo.miles(p.lat, p.lng, it.lat, it.lng) < stepMiles * 0.35 }
            val c = snapped?.let { LatLng(it.lat, it.lng) } ?: p
            val townName = town?.city?.ifBlank { null }?.let { "$it, ${town.state}" }
            val label = when {
                snapped != null -> "near $townName"
                town != null && townName != null -> {
                    val mi = Geo.miles(town.lat, town.lng, c.lat, c.lng).roundToInt()
                    val brg = (Math.toDegrees(atan2(sin(Math.toRadians(c.lng - town.lng)) * cos(Math.toRadians(c.lat)),
                        cos(Math.toRadians(town.lat)) * sin(Math.toRadians(c.lat)) - sin(Math.toRadians(town.lat)) * cos(Math.toRadians(c.lat)) * cos(Math.toRadians(c.lng - town.lng)))) + 360) % 360
                    "$mi mi ${listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[((brg + 22.5) / 45).toInt() % 8]} of $townName"
                }
                else -> "along the route"
            }
            if (out.none { Geo.miles(it.center, c) < stepMiles * 0.4 } && hasCampAndGym(c, intent) && gymMinutes(c) <= intent.maxToGymMin + 25) {
                out += Area(out.size, c, label,
                    ranked.filter { kmBetween(c, it.place.pos) <= 15 }, ranked.filter { kmBetween(c, it.place.pos) <= 35 }, project(c, path).first)
            }
            along += stepMiles
        }
        if (intent.end != null) {
            out += Area(out.size, end, "near ${intent.end.name}", ranked.filter { kmBetween(end, it.place.pos) <= 15 },
                ranked.filter { kmBetween(end, it.place.pos) <= 35 }, 1.0, isEnd = true)
        }
        for (a in out) {
            val (m, g) = campGym(a.center, intent)
            // No camp inside the radius: the planner will reach farther, so count the drive from the area itself, plus some.
            a.gymMin = if (a.isStart || a.isEnd) minOf(m, gymMinutes(a.center)) else if (m >= 900) gymMinutes(a.center) + 20 else m
            a.gateway = g ?: data.gyms.minByOrNull { Geo.miles(a.center.lat, a.center.lng, it.lat, it.lng) }
            a.remoteMin = intent.maxToGymMin + 25.0
        }
        return out
    }

    private fun hasCampAndGym(c: LatLng, intent: Intent): Boolean {
        val campMiles = times.maxCrowMiles(intent.campRadiusMin * 1.3)
        val gymMiles = times.maxCrowMiles((intent.campRadiusMin + intent.maxToGymMin) * 1.3)
        val rules = intent.campRules()
        return data.camps.any { com.pfmap.app.trip.CampFacts.allowed(it, rules) && Geo.miles(c, it.pos) <= campMiles } &&
            data.gyms.any { Geo.miles(c.lat, c.lng, it.lat, it.lng) <= gymMiles }
    }

    /** Value of the walks a stretch of [budget] minutes can hold, skipping [taken]; picks best-first. */
    private fun picks(pool: List<ScoredPlace>, budget: Int, taken: Set<String>): List<ScoredPlace> {
        val out = ArrayList<ScoredPlace>()
        var left = budget
        for (p in pool) {
            if (p.place.id in taken) continue
            val cost = p.place.dwellMin + 15
            if (cost > left) continue
            out += p
            left -= cost
            if (left < 30) break
        }
        return out
    }

    private fun value(ps: List<ScoredPlace>): Double {
        var v = 0.0
        ps.sortedByDescending { it.score }.forEachIndexed { i, p -> v += p.score * when (i) { 0 -> 1.0; 1 -> 0.8; 2 -> 0.6; else -> 0.45 } }
        return v
    }

    private fun morningValue(pool: List<ScoredPlace>, budget: Int, taken: Set<String>) = value(picks(pool, budget, taken))

    // ---------------------------------------------------------------- choosing where to wake up

    private fun dateOf(intent: Intent, day: Int) = Dates.plusDays(intent.startDate, day - 1)

    /** Day numbers (1-based) a block covers, for every week of the trip it fits in. */
    private fun blockOccurrences(b: RecBlock, intent: Intent): List<List<Int>> {
        val wd = b.days.map { Weekdays.parse(it) }.filter { it >= 0 }
        if (wd.isEmpty()) return emptyList()
        val out = ArrayList<List<Int>>()
        for (d in 1..intent.days) {
            if (Weekdays.index(dateOf(intent, d)) != wd.first()) continue
            val run = wd.indices.map { d + it }
            val ok = run.all { it <= intent.days } && run.zip(wd).all { (day, w) -> Weekdays.index(dateOf(intent, day)) == w }
            // A recreation day keeps you at its area overnight; the first morning has to come from somewhere.
            if (ok && run.first() >= 2) out += run
        }
        return out
    }

    /** Hops longer than the daily limit are allowed only when nothing else connects ([slack] > 1). */
    private var slack = 1.0

    /**
     * A moving day's driving: camp to this morning's club, the club's town to the next area's club town
     * (where the evening's work is), and from there to camp.
     */
    private fun dayDrive(a: Area, b: Area): Double {
        val from = if (viaGateway(a)) a.gateway?.let { LatLng(it.lat, it.lng) } ?: a.center else a.center
        val to = if (viaGateway(b)) b.gateway?.let { LatLng(it.lat, it.lng) } ?: b.center else b.center
        // Into a far area you sleep by its gateway club the night before, so the evening leg is short.
        val evening = if (viaGateway(b)) 20.0 else b.gymMin
        return a.gymMin + times.minutes(from, to, 0) * pad + evening
    }

    /** Max minutes to a club before a recreation block is entered and left through its gateway town (null: no block). */
    private var gatewayAbove: Double? = null

    private fun viaGateway(a: Area): Boolean = gatewayAbove?.let { a.gymMin > it } ?: false

    private fun driveOk(a: Area, b: Area, intent: Intent): Boolean = dayDrive(a, b) <= intent.maxDriveMin * slack

    private fun driveMin(a: Area, b: Area) = times.minutes(a.center, b.center, 2) * pad

    /**
     * Best runs of mornings. A run is consecutive mornings in one area; every day of a run but its last
     * is spent there (a recreation day, or a linger day that still works). Runs move forward along the
     * line of travel and every hop fits the drive limit.
     */
    private fun solve(areas: List<Area>, intent: Intent, rec: Set<Int>, block: RecBlock?, anchorAreas: List<Int>, label: String): Option? {
        gatewayAbove = block?.let { if (it.shower == "daily") null else it.maxDetourMin.toDouble() }
        val nDays = intent.days
        val nA = areas.size
        val full = (1 shl anchorAreas.size) - 1
        val endArea = areas.firstOrNull { it.isEnd }
        fun bit(a: Int) = anchorAreas.indexOf(a).let { if (it < 0) 0 else 1 shl it }
        // A block needs a rich area.
        val blockOk: (Area) -> Boolean = { a -> block == null || a.good >= block.minPlaces }

        // best[d][a][mask]: best value with a run starting on day d in area a.
        val inf = Double.NEGATIVE_INFINITY
        val best = Array(nDays + 2) { Array(nA) { DoubleArray(full + 1) { inf } } }
        val from = HashMap<Triple<Int, Int, Int>, Triple<Int, Int, Int>>()
        val startArea = areas.first { it.isStart }.idx
        best[1][startArea][bit(startArea)] = 0.0

        fun runValue(a: Area, d0: Int, len: Int): Double? {
            // A remote area (no club near its camps) is only for whole recreation days, not work days.
            // Must-sees are exempt: you asked to go there, so a far club is the price of it.
            if (a.remote && !a.isStart && a.idx !in anchorAreas && (d0 until d0 + len - 1).none { it in rec }) return null
            val taken = HashSet<String>()
            var v = 0.0
            for (k in 0 until len) {
                val day = d0 + k
                val stays = k < len - 1
                val isRec = day in rec
                if (isRec && !stays && !(day == nDays && endArea == null)) return null // a recreation day can't end with a move
                if (stays && !isRec) v -= 0.25 // lingering on a work day: allowed, not preferred
                if (isRec && !blockOk(a)) return null
                val ps = picks(if (isRec) a.wide else a.near, if (isRec) 420 else 180, taken)
                ps.forEach { taken += it.place.id }
                v += value(ps)
                // Far from a club costs time every day there (the shower, the work town).
                v -= 0.004 * minOf(a.gymMin, 150.0)
            }
            return v
        }

        var bestFinal = inf
        var bestState: Triple<Int, Int, Int>? = null
        var bestFinalArea = -1
        for (d in 1..nDays) for (ai in 0 until nA) for (mask in 0..full) {
            val cur = best[d][ai][mask]
            if (cur == inf) continue
            val a = areas[ai]
            for (len in 1..(nDays - d + 1)) {
                val rv = runValue(a, d, len) ?: continue
                val lastDay = d + len - 1
                val v = cur + rv
                if (lastDay == nDays) {
                    // Tonight's camp: near the end, or near the next area ahead, or here when open-ended.
                    val finals = when {
                        lastDay in rec -> listOf(a)
                        endArea != null -> listOf(endArea)
                        else -> areas.filter { it.idx == ai || (!it.isStart && it.t > a.t && driveOk(a, it, intent)) }
                    }
                    for (f in finals) {
                        if (f.idx != ai && !driveOk(a, f, intent)) continue
                        if (f.idx == ai && lastDay !in rec && endArea == null && a.isStart) continue
                        // The last night's area is tomorrow's, after the trip: it doesn't count as a visit.
                        val m2 = mask
                        var bonus = if (f.idx == ai) 0.0 else 0.3 * morningValue(f.near, 180, emptySet()) - 0.002 * driveMin(a, f)
                        // Open-ended trips ("southwest over a few days") are about getting somewhere too.
                        if (endArea == null) bonus += 0.6 * f.t
                        val total = v + bonus - (if (m2 != full) 100.0 * Integer.bitCount(full and m2.inv()) else 0.0)
                        if (total > bestFinal) { bestFinal = total; bestState = Triple(d, ai, mask); bestFinalArea = f.idx }
                    }
                    continue
                }
                val nd = lastDay + 1
                for (b in areas) {
                    if (b.idx == ai || b.isStart || b.isEnd) continue
                    if (b.t < a.t - 0.03 || !driveOk(a, b, intent)) continue
                    val m2 = mask or bit(b.idx)
                    // Long days cost more than their minutes: past ~60% of the limit, driving eats the walks and the work.
                    val dd = dayDrive(a, b)
                    val nv = v - 0.002 * driveMin(a, b) - 0.006 * max(0.0, dd - 0.6 * intent.maxDriveMin)
                    if (nv > best[nd][b.idx][m2]) {
                        best[nd][b.idx][m2] = nv
                        from[Triple(nd, b.idx, m2)] = Triple(d, ai, mask)
                    }
                }
            }
        }
        val s = bestState ?: return null
        val runs = ArrayList<Pair<Int, Int>>()
        var st: Triple<Int, Int, Int>? = s
        while (st != null) { runs += st.first to st.second; st = from[st] }
        runs.reverse()
        val visited = runs.map { it.second }.toSet()
        val missing = anchorAreas.filter { it !in visited }.map { areas[it].name }
        return Option(label, rec, block, runs, bestFinalArea, bestFinal + (if (missing.isEmpty()) 0.0 else 100.0 * missing.size), missing)
    }

    private fun morningAreas(runs: List<Pair<Int, Int>>, nDays: Int): IntArray {
        val out = IntArray(nDays)
        for ((i, r) in runs.withIndex()) {
            val endDay = runs.getOrNull(i + 1)?.first?.minus(1) ?: nDays
            for (d in r.first..endDay) out[d - 1] = r.second
        }
        return out
    }

    // ---------------------------------------------------------------- planner hand-off

    /**
     * Nights become stops: night d sleeps near the area of morning d+1 (the last night near the final
     * area). Consecutive nights near one area are one stop with extra stay days; each move is a one-day
     * leg. A token last stop gives the final night a camp (the planner's last day never camps).
     */
    private fun toTrip(intent: Intent, areas: List<Area>, runs: List<Pair<Int, Int>>, finalArea: Int, start: LatLng, end: LatLng, endName: String,
                       gateway: Pair<Int, Area>? = null): Trip {
        val nDays = intent.days
        val mornings = morningAreas(runs, nDays)
        val home = intent.endIsHome && intent.end != null
        // What each night sleeps near: (key, name, point, radius).
        data class Night(val key: String, val name: String, val pos: LatLng, val radius: Int)
        val nights = (1..(if (home) nDays - 1 else nDays)).map { d ->
            val g = gateway?.second?.gateway
            if (gateway != null && g != null && d == gateway.first - 1) {
                Night("g${gateway.second.idx}", "${g.city.ifBlank { g.name }} (gateway)", LatLng(g.lat, g.lng), intent.maxToGymMin)
            } else {
                val a = areas[if (d < nDays) mornings[d] else finalArea]
                Night("a${a.idx}", if (a.isEnd) endName else a.name.removePrefix("around ").removePrefix("near "), a.center, intent.campRadiusMin)
            }
        }
        val stops = ArrayList<Stop>()
        stops += Stop("start", intent.start.name, start.lat, start.lng)
        var i = 0
        while (i < nights.size) {
            var j = i
            while (j + 1 < nights.size && nights[j + 1].key == nights[i].key) j++
            val n = nights[i]
            stops += Stop("${n.key}-${i + 1}", n.name, round(n.pos.lat), round(n.pos.lng),
                stayDays = j - i, radiusMin = n.radius, sleepNear = true)
            i = j + 1
        }
        if (home) stops += Stop("end", intent.end!!.name, end.lat, end.lng)
        else stops.last().let { stops += Stop("tail", it.name, it.lat, it.lng) }
        val legs = (0 until stops.size - 1).map { Leg(LegMode.FIXED, 1) }
        val total = legs.size + stops.sumOf { it.stayDays }
        return Trip(
            name = intent.title, startDate = intent.startDate, targetDays = total, stops = stops, legs = legs,
            rules = Rules(maxDriveMin = intent.maxDriveMin, maxToGymMin = intent.maxToGymMin, maxNightsPerCamp = 3,
                padPercent = 10, verifiedOnly = intent.verifiedCampsOnly, pace = Pace.BALANCED,
                driveInOnly = intent.driveInOnly, vehicleOnly = intent.vehicleOnly, freeOnly = intent.freeOnly),
        )
    }

    // ---------------------------------------------------------------- timing the days

    private fun gymRef(c: Club) = GymRef(c.id, c.name, c.fullAddress, c.lat, c.lng, c.hours, c.phone)
    private fun campRef(c: Camp) = CampRef(c.id, c.name, c.lat, c.lng, c.sourceLabel, c.place, c.note, c.url)
    private fun visit(s: ScoredPlace, minutes: Int) = Visit(s.place.id, s.place.name, s.place.kind, s.why, s.place.lat, s.place.lng, minutes, s.place.mapUrl, s.place.image)

    /** Minutes the work of each day should take, honouring the weekly total and the overrides. */
    private fun workTargets(intent: Intent, rec: Set<Int>): Pair<IntArray, List<String>> {
        val w = intent.work
        val out = IntArray(intent.days)
        val notes = ArrayList<String>()
        if (w.weeklyHours <= 0) return out to notes
        val off = w.offDays.map { Weekdays.parse(it) }.toSet()
        val maxDay = (w.maxDailyHours * 60).roundToInt()
        val overrides = intent.overrides.associateBy { it.date }
        // Group trip days by Monday-based week.
        val weeks = (1..intent.days).groupBy { Math.floorDiv(Dates.toEpochDay(dateOf(intent, it)) + 3, 7L) }
        for ((_, days) in weeks) {
            var need = (w.weeklyHours * 60).roundToInt()
            val workDays = ArrayList<Int>()
            for (d in days) {
                val date = dateOf(intent, d)
                val o = overrides[date]
                when {
                    o?.workHours != null -> { out[d - 1] = (o.workHours * 60).roundToInt(); need -= out[d - 1] }
                    d in rec || o?.recreation == true || Weekdays.index(date) in off -> {}
                    else -> workDays += d
                }
            }
            val outside = if (w.offTripDaysCount) (0..6).count { wd -> days.none { Weekdays.index(dateOf(intent, it)) == wd } && wd !in off } else 0
            val slots = workDays.size + outside
            if (slots == 0) { if (need > 0) notes += "No work days left in the week of ${dateOf(intent, days.first())} for ${w.weeklyHours}h."; continue }
            val per = need.toDouble() / slots
            val each = (Math.ceil(per / 15.0) * 15).toInt().coerceAtMost(maxDay)
            if (per > maxDay) notes += "The week of ${Dates.short(dateOf(intent, days.first()))} needs ${Planner.fmtMin(per.roundToInt())}/day of ${w.label}, above the ${w.maxDailyHours}h limit; short by ${Planner.fmtMin(((per - maxDay) * slots).roundToInt())}."
            for (d in workDays) out[d - 1] = each
        }
        return out to notes
    }

    private fun schedule(intent: Intent, areas: List<Area>, mornings: IntArray, finalArea: Int, rec: Set<Int>, block: RecBlock?, blockShowerIn: String,
                         plan: Plan, problems: MutableList<String>): List<WanderDay> {
        var afterDark = 0
        val (work, workNotes) = workTargets(intent, rec)
        problems += workNotes
        val taken = HashSet<String>()
        val out = ArrayList<WanderDay>()
        val overrides = intent.overrides.associateBy { it.date }
        val recSorted = rec.sorted()
        // The block's shower plan: an evening shower on its last day, or mornings around it when the club is far.
        val blockShower = blockShowerIn

        for (d in 1..intent.days) {
            val date = dateOf(intent, d)
            val pd = plan.days.getOrNull(d - 1)
            val a = areas[mornings[d - 1]]
            val nextArea = if (d < intent.days) areas[mornings[d]] else areas[finalArea]
            val prev: LatLng = if (d == 1) LatLng(intent.start.lat, intent.start.lng)
            else plan.days.getOrNull(d - 2)?.campId?.let { data.campById[it]?.pos } ?: a.center
            val gym = pd?.gymId?.let { data.gymById[it] }
            val camp = pd?.campId?.let { data.campById[it] }
            val homeDay = d == intent.days && intent.endIsHome && intent.end != null
            val nextGym = plan.days.getOrNull(d)?.gymId?.let { data.gymById[it] }
                ?: camp?.let { c -> data.gyms.minByOrNull { Geo.miles(c.lat, c.lng, it.lat, it.lng) } }
            val tz = Zones.at(a.center.lat, a.center.lng, data.gyms)
            val sun = Sun.day(date, a.center.lat, a.center.lng, tz)
            val o = overrides[date]
            val isRec = d in rec || o?.recreation == true
            val moving = !isRec && nextArea.idx != a.idx
            val mode = when { isRec -> "recreation"; homeDay -> "final"; moving -> "travel"; else -> "linger" }

            var shower = o?.shower ?: intent.shower.timing
            if (block != null && recSorted.isNotEmpty()) {
                val i = recSorted.indexOf(d)
                when (blockShower) {
                    "evening_last_day" -> if (i >= 0) shower = if (i == recSorted.lastIndex) "evening" else "none"
                    "mornings_around" -> if (i >= 0) shower = if (i == 0) "first_thing" else "none"
                }
            }

            val notes = ArrayList<String>()
            val events = ArrayList<Event>()
            var driveTotal = 0
            fun ev(kind: String, s: Int, e: Int, title: String, place: String = "", pos: LatLng? = null, url: String = "", note: String = "") {
                if (e <= s) return
                events += Event(date, Clock.fmt(s), Clock.fmt(e), Zones.toUtcMillis(date, s, tz), Zones.toUtcMillis(date, e, tz), kind, title, place,
                    pos?.lat, pos?.lng, url, note)
            }
            fun drive(from: LatLng, to: LatLng, campEnds: Int): Int {
                val m = (Math.ceil(times.minutes(from, to, campEnds) * pad / 5.0) * 5).toInt()
                driveTotal += m
                return m
            }

            val earliest = Clock.parse(intent.earliestStart) ?: 6 * 60
            var t = max(earliest, (sun.goldenMorning.start / 5) * 5)
            var here = prev
            val showerMin = intent.shower.minutes
            val target = work[d - 1]
            // Work: dinner peak first (17:00-21:00), then the lunch peak ending 14:00, then later evening.
            val workB = min(target, 240)
            var rest = target - workB
            val workALen = min(rest, 210)
            rest -= workALen
            val lateExtra = min(rest, 90)
            rest -= lateExtra
            val workAStart = if (workALen > 0) 14 * 60 - workALen else -1

            fun doShower(at: Int, g: Club?): Int {
                if (g == null) { notes += "No Planet Fitness found for today's shower."; return at }
                val dm = drive(here, LatLng(g.lat, g.lng), if (here == prev) 1 else 0)
                var s = at + dm
                OpeningHours.window(g.hours, Weekdays.index(date))?.let { w ->
                    if (s < w.first) { notes += "${g.name} opens at ${Clock.fmt(w.first)}."; s = w.first }
                    if (s + showerMin > w.last) notes += "${g.name} closes at ${Clock.fmt(w.last)}: shower earlier or at another club."
                }
                ev("shower", s, s + showerMin, "Shower · ${g.name}", g.fullAddress, LatLng(g.lat, g.lng), g.url,
                    listOf(g.hours.takeIf { it.isNotBlank() }?.let { "Hours: ${HoursText.short(it)}" }, if (dm > 0) "$dm min drive" else null).filterNotNull().joinToString(" · "))
                here = LatLng(g.lat, g.lng)
                return s + showerMin
            }

            fun outing(until: Int, pool: List<ScoredPlace>, budget: Int): List<Visit> {
                val chosen = picks(pool, budget, taken).toMutableList()
                // Visit in nearest-next order from where you are.
                val order = ArrayList<ScoredPlace>()
                var pos = here
                while (chosen.isNotEmpty()) {
                    val n = chosen.minBy { Geo.miles(pos, it.place.pos) }
                    order += n; chosen.remove(n); pos = n.place.pos
                }
                val visits = ArrayList<Visit>()
                for (p in order) {
                    val dm = (Math.ceil(times.minutes(here, p.place.pos, if (here == prev) 1 else 0) * pad / 5.0) * 5).toInt()
                    val dwell = p.place.dwellMin
                    if (t + dm + dwell > until) continue
                    driveTotal += dm
                    t += dm
                    val light = when {
                        t < sun.goldenMorning.end -> "golden hour"
                        t + dwell > sun.goldenEvening.start && t < sun.goldenEvening.end -> "golden hour"
                        else -> ""
                    }
                    ev("outing", t, t + dwell, p.place.name, p.place.kind, p.place.pos, p.place.mapUrl,
                        listOf(p.why, light.takeIf { it.isNotBlank() }, p.place.description.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" · "))
                    visits += visit(p, dwell)
                    taken += p.place.id
                    t += dwell
                    here = p.place.pos
                }
                return visits
            }

            val visits = ArrayList<Visit>()
            if (shower == "first_thing") t = doShower(t, gym)

            if (isRec) {
                // A whole day here: walks from first light to the end of golden hour, a break at midday.
                val endLight = sun.goldenEvening.end
                val midday = (sun.solarNoon / 15) * 15
                visits += outing(midday, a.wide, (midday - t).coerceAtLeast(0))
                ev("break", max(t, midday - 15), max(t, midday - 15) + 45, "Lunch break")
                t = max(t, midday - 15) + 45
                visits += outing(endLight, a.wide, (endLight - t).coerceAtLeast(0))
                if (t < sun.goldenEvening.start - 30) {
                    ev("light", sun.goldenEvening.start, sun.goldenEvening.end, "Golden hour", a.name, a.center,
                        note = "Free time until then; revisit the best spot of the day for the low light")
                    t = sun.goldenEvening.end
                }
                if (shower == "evening") t = doShower(max(t, sun.goldenEvening.end - 15), gym)
                if (camp != null) {
                    val dm = drive(here, camp.pos, 1)
                    ev("camp", t + dm, t + dm + 30, "Camp · ${camp.name}", camp.place, camp.pos, camp.url, camp.sourceLabel)
                }
            } else {
                // Morning walks, then the shower, then work, then on to tonight's area.
                val gymPos = gym?.let { LatLng(it.lat, it.lng) }
                val gymDrive = gymPos?.let { (times.minutes(a.center, it, 0) * pad).roundToInt() } ?: 0
                val showerBy = when {
                    workAStart > 0 -> workAStart - 5
                    moving -> min(13 * 60, 17 * 60 - driveMin(a, nextArea).roundToInt() - 15)
                    else -> 13 * 60
                }
                val outingUntil = if (shower == "after_outing") showerBy - showerMin - gymDrive else showerBy
                visits += outing(outingUntil, a.near, (outingUntil - t).coerceAtLeast(0))
                if (shower == "after_outing") t = doShower(t, gym)
                val town = gym?.city?.ifBlank { null } ?: a.name.removePrefix("around ")
                val nextTownGym = if (homeDay) null else nextGym
                val dest: LatLng = when {
                    homeDay -> LatLng(intent.end!!.lat, intent.end.lng)
                    moving -> nextTownGym?.let { LatLng(it.lat, it.lng) } ?: camp?.pos ?: nextArea.center
                    else -> gymPos ?: a.center
                }
                val destName = if (homeDay) intent.end!!.name else nextTownGym?.city?.ifBlank { null } ?: nextArea.name.removePrefix("around ")
                var driven = false
                fun driveOn() {
                    if (driven || !(moving || homeDay)) return
                    val dm = drive(here, dest, 0)
                    if (dm > 0) ev("drive", t, t + dm, "Drive to $destName", note = "about ${Planner.fmtMin(dm)}")
                    t += dm
                    here = dest
                    driven = true
                }
                // Nothing to walk this morning: get the drive done early and spend the day at the next area.
                val early = visits.isEmpty() && (moving || homeDay)
                if (early) {
                    driveOn()
                    val until = if (workAStart > 0) workAStart - 10 else 13 * 60
                    if (until - t >= 50) visits += outing(until, if (homeDay) a.near else nextArea.near, until - t)
                }
                if (workALen > 0) {
                    val s = max(t, workAStart)
                    val lunchTown = if (early) destName else town
                    ev("work", s, s + workALen, "${intent.work.label} · $lunchTown (lunch)", (if (early) nextTownGym?.cityLine else gym?.cityLine).orEmpty(), here)
                    t = s + workALen
                }
                if (shower == "evening" && !moving) t = doShower(t, gym)
                driveOn()
                // An unhurried gap before the dinner rush: one more walk, ideally in golden hour.
                val workBStart = max(t, 17 * 60)
                if (workBStart - t >= 50) {
                    val pool = (if (moving) nextArea.near else a.near)
                    visits += outing(workBStart - 10, pool, workBStart - 10 - t)
                }
                val bStart = max(t, workBStart)
                if (workB > 0) {
                    val town2 = if (moving) nextTownGym?.city?.ifBlank { null } ?: nextArea.name.removePrefix("around ") else town
                    val len = workB + lateExtra
                    ev("work", bStart, bStart + len, "${intent.work.label} · $town2 (dinner)", (if (moving) nextTownGym?.cityLine else gym?.cityLine).orEmpty(), here)
                    t = bStart + len
                    if (t > 22 * 60 + 30) notes += "Work runs past 22:30; consider a shorter drive or fewer hours today."
                }
                if (rest > 0) notes += "${Planner.fmtMin(rest)} of today's ${intent.work.label} didn't fit; it needs another day."
                if (shower == "evening" && moving) t = doShower(t, nextGym)
                if (!homeDay && camp != null) {
                    val dm = drive(here, camp.pos, 1)
                    ev("camp", t + dm, t + dm + 30, "Camp · ${camp.name}", camp.place, camp.pos, camp.url, camp.sourceLabel)
                    if (t + dm > sun.civilDusk) afterDark++
                }
            }
            if (driveTotal > intent.maxDriveMin) notes += "Driving totals ${Planner.fmtMin(driveTotal)}, over the ${Planner.fmtMin(intent.maxDriveMin)} limit."
            camp?.let { c -> Planner.seasonWarning(c, date)?.let { notes += it } }
            weather?.invoke(a.center, date)?.let { w -> notes += w.describe() }
            if (d == 1 && a.near.isEmpty() && !isRec) notes += "Nothing that fits your taste right around ${intent.start.name}; the day starts with the shower."

            out += WanderDay(
                day = d, date = date, weekday = Weekdays.long(date), timeZone = tz, mode = mode,
                area = a.name, sun = sun, outings = visits, gym = gym?.let { gymRef(it) },
                showered = when (shower) { "none" -> "no shower"; "first_thing" -> "morning, before walks"; "evening" -> "evening"; else -> "morning, after walks" },
                workMin = events.filter { it.kind == "work" }.sumOf { minutesBetween(it.start, it.end) },
                driveMin = driveTotal, camp = if (homeDay) null else camp?.let { campRef(it) }, events = events.sortedBy { it.startUtc }, notes = notes,
            )
        }
        if (afterDark >= 2) problems += "Evening work ends after dark, so $afterDark nights reach camp in the dark: pass the camp in daylight when the route allows, or pick spots right off a paved road."
        else if (afterDark == 1) problems += "One night reaches camp after dark; scout it on the way past if you can."
        return out
    }

    private fun minutesBetween(a: String, b: String): Int = (Clock.parse(b) ?: 0) - (Clock.parse(a) ?: 0)

    companion object {
        fun round(v: Double) = Math.round(v * 1e4) / 1e4

        fun headingDegrees(h: String): Double? {
            val s = h.trim().lowercase().replace("-", "").replace(" ", "")
            if (s.isEmpty()) return null
            s.toDoubleOrNull()?.let { return it }
            val map = mapOf(
                "n" to 0.0, "north" to 0.0, "nne" to 22.5, "ne" to 45.0, "northeast" to 45.0, "ene" to 67.5, "e" to 90.0, "east" to 90.0,
                "ese" to 112.5, "se" to 135.0, "southeast" to 135.0, "sse" to 157.5, "s" to 180.0, "south" to 180.0, "ssw" to 202.5,
                "sw" to 225.0, "southwest" to 225.0, "wsw" to 247.5, "w" to 270.0, "west" to 270.0, "wnw" to 292.5, "nw" to 315.0,
                "northwest" to 315.0, "nnw" to 337.5,
            )
            return map[s]
        }
    }
}

private object HoursText {
    fun short(raw: String): String = com.pfmap.app.data.Hours.humanize(raw).joinToString("; ").take(120)
}
