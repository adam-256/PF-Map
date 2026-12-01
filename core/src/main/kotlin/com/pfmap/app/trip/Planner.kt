package com.pfmap.app.trip

import com.pfmap.app.data.Club
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Everything the planner chooses from. */
class TripData(val camps: List<Camp>, val gyms: List<Club>) {
    val campById: Map<String, Camp> = camps.associateBy { it.id }
    val gymById: Map<String, Club> = gyms.associateBy { it.id }
}

/** One option offered when the user swaps a night's camp or a morning's gym. */
data class Alternative(
    val campId: String? = null,
    val gymId: String? = null,
    val title: String,
    val subtitle: String,
    /** This day's padded drive with this choice. */
    val driveMin: Int,
    /** The following day's padded drive (camp swaps), or -1. */
    val nextDriveMin: Int,
    /** Change in the two days' driving vs the current choice. */
    val deltaMin: Int,
    val current: Boolean,
    val tier: Int = 0,
)

private const val INF = Double.MAX_VALUE
private const val GYMS_PER_CAMP = 3
private const val MAX_CANDIDATES = 2200

/**
 * Turns a [Trip] into a day-by-day [Plan]: one Planet Fitness every morning, one drive-in dispersed
 * camp every night, never more than the daily driving limit.
 *
 * It is a dynamic program over (night, camp, nights-in-a-row) that minimises a convex cost of each
 * day's driving (so drives come out even), plus small costs for relocating, staying put and using a
 * less certain camp. User pins fix individual nights/mornings; avoided camps and clubs are dropped.
 * If the hard limits can't be met it re-plans with soft limits and reports exactly which days break
 * them, so the user always gets a plan plus a list of fixes.
 */
class Planner(private val data: TripData, private val times: DriveTimes) {
    /** Where the last plan spent its time (for tuning). */
    @Volatile var lastTimings: String = ""

    private val gymGrid = Grid(data.gyms.size, { data.gyms[it].lat }, { data.gyms[it].lng }, 0.5)

    fun plan(tripIn: Trip): Plan {
        val trip = tripIn.normalized()
        if (trip.stops.size < 2) return emptyPlan(trip, "Add a start and an end to plan a trip.")
        val hard = Session(trip, soft = false)
        val result = hard.run() ?: Session(trip, soft = true).also { it.hardFailure = hard.failure }.run()
        return result ?: emptyPlan(trip, "No drive-in camps with a Planet Fitness nearby were found along this route.")
    }

    /** Fewest days leg [leg] can be driven in under the current rules (estimates). */
    fun fastestDays(tripIn: Trip, leg: Int): Int {
        val s = Session(tripIn.normalized(), soft = false)
        return s.fastest(leg).takeIf { it > 0 } ?: Session(tripIn.normalized(), soft = true).fastest(leg).coerceAtLeast(1)
    }

    // ------------------------------------------------------------------ alternatives

    fun campAlternatives(tripIn: Trip, plan: Plan, day: Int, limit: Int = 30): List<Alternative> {
        val trip = tripIn.normalized()
        val d = plan.days.getOrNull(day - 1) ?: return emptyList()
        if (d.campId == null) return emptyList()
        val pad = 1 + trip.rules.padPercent / 100.0
        val cap = trip.rules.maxDriveMin.toDouble()
        val prev = prevPoint(trip, plan, day)
        val gym = data.gymById[d.gymId] ?: return emptyList()
        val visit = trip.stops.firstOrNull { it.id == d.visitStopId }?.pos
        val next = plan.days.getOrNull(day)
        val nextVisit = next?.let { n -> trip.stops.firstOrNull { it.id == n.visitStopId }?.pos }
        val nextNight: LatLng? = next?.let { n ->
            if (n.campId == null) trip.stops.last().pos else data.campById[n.campId]?.pos
        }
        val nextStays = next?.stayedPut == true
        val region = stayRegion(trip, d)
        val maxCrow = times.maxCrowMiles(cap / pad)
        val from = visit ?: gym.pos()

        fun inDrive(c: Camp): Double = (times.minutes(prev, gym.pos(), if (day == 1) 0 else 1) +
            (if (visit != null) times.minutes(gym.pos(), visit, 0) else 0.0) +
            times.minutes(from, c.pos, 1)) * pad

        fun outDrive(c: Camp): Double {
            if (next == null || nextNight == null) return 0.0
            val gyms = gymsNear(c.pos, 1, trip.rules.maxToGymMin / pad * 1.3, trip.avoidGyms, 3)
            val night = if (nextStays) c.pos else nextNight
            return gyms.minOfOrNull { (gi, tg) ->
                val g = data.gyms[gi].pos()
                tg + (if (nextVisit != null) times.minutes(g, nextVisit, 0) + times.minutes(nextVisit, night, if (next.campId != null) 1 else 0)
                else times.minutes(g, night, if (next.campId != null) 1 else 0))
            }?.times(pad) ?: INF
        }

        val current = data.campById[d.campId]
        val curTotal = current?.let { inDrive(it) + outDrive(it) } ?: INF
        val out = ArrayList<Pair<Alternative, Double>>()
        for (c in data.camps) {
            if (c.id in trip.avoidCamps || (!CampFacts.allowed(c, trip.rules) && c.id != d.campId)) continue
            if (fastMiles(from.lat, from.lng, c.lat, c.lng) > maxCrow) continue
            if (nextNight != null && !nextStays && fastMiles(c.lat, c.lng, nextNight.lat, nextNight.lng) > maxCrow * 1.1) continue
            if (region != null && times.minutes(region.pos, c.pos, 1) * pad > region.radiusMin && c.id != d.campId) continue
            val a = inDrive(c)
            if (a > cap * 1.05 && c.id != d.campId) continue
            val b = outDrive(c)
            if (b > cap * 1.05 && c.id != d.campId) continue
            val score = a + b + TIER_COST[c.tier.coerceIn(1, 3)]
            out += Alternative(
                campId = c.id, title = c.name, subtitle = listOf(c.sourceLabel, c.place).filter { it.isNotBlank() }.joinToString(" · "),
                driveMin = a.roundToInt(), nextDriveMin = if (next != null) b.roundToInt() else -1,
                deltaMin = if (curTotal < INF) (a + b - curTotal).roundToInt() else 0,
                current = c.id == d.campId, tier = c.tier,
            ) to score
        }
        return out.sortedBy { it.second }.take(limit).map { it.first }.let { list ->
            if (list.none { it.current } && current != null) {
                listOf(Alternative(current.id, null, current.name, current.sourceLabel, 0, -1, 0, true, current.tier)) + list
            } else list
        }
    }

    fun gymAlternatives(tripIn: Trip, plan: Plan, day: Int, limit: Int = 20): List<Alternative> {
        val trip = tripIn.normalized()
        val d = plan.days.getOrNull(day - 1) ?: return emptyList()
        val pad = 1 + trip.rules.padPercent / 100.0
        val prev = prevPoint(trip, plan, day)
        val prevEnds = if (day == 1) 0 else 1
        val visit = trip.stops.firstOrNull { it.id == d.visitStopId }?.pos
        val night = d.campId?.let { data.campById[it]?.pos } ?: trip.stops.last().pos
        val nightEnds = if (d.campId != null) 1 else 0
        val limitMin = max(trip.rules.maxToGymMin.toDouble(), 30.0) * 1.5
        val cands = gymsNear(prev, prevEnds, limitMin / pad, trip.avoidGyms, 40)
        val curGym = data.gymById[d.gymId]
        fun total(g: Club, tg: Double): Double = (tg + (if (visit != null) times.minutes(g.pos(), visit, 0) + times.minutes(visit, night, nightEnds)
        else times.minutes(g.pos(), night, nightEnds))) * pad
        val curTotal = curGym?.let { total(it, times.minutes(prev, it.pos(), prevEnds)) } ?: INF
        return cands.map { (gi, tg) ->
            val g = data.gyms[gi]
            val t = total(g, tg)
            Alternative(
                gymId = g.id, title = g.name, subtitle = "${(tg * pad).roundToInt()} min from " + (if (day == 1) "start" else "camp") +
                    (if (g.cityLine.isNotBlank()) " · ${g.cityLine}" else ""),
                driveMin = t.roundToInt(), nextDriveMin = -1,
                deltaMin = if (curTotal < INF) (t - curTotal).roundToInt() else 0, current = g.id == d.gymId,
            ) to t
        }.sortedBy { it.second }.take(limit).map { it.first }
    }

    private fun prevPoint(trip: Trip, plan: Plan, day: Int): LatLng =
        if (day <= 1) trip.stops.first().pos
        else plan.days[day - 2].campId?.let { data.campById[it]?.pos } ?: trip.stops.first().pos

    private fun stayRegion(trip: Trip, d: PlanDay): Stop? {
        if (d.dayKind == DayKind.STAY) return trip.stops.firstOrNull { Trip.stayKey(it) == d.seg }
        if (d.dayKind == DayKind.ARRIVE) return trip.stops.firstOrNull { it.id == d.visitStopId && it.anchored }
        return null
    }

    /** Clubs within [maxMin] unpadded minutes of [p], nearest first: (index into data.gyms, minutes). */
    private fun gymsNear(p: LatLng, campEnds: Int, maxMin: Double, avoid: Set<String>, k: Int): List<Pair<Int, Double>> {
        val r = times.maxCrowMiles(maxMin)
        val out = ArrayList<Pair<Int, Double>>()
        gymGrid.forEachNear(p.lat, p.lng, r) { gi ->
            val g = data.gyms[gi]
            if (g.id in avoid) return@forEachNear
            if (fastMiles(p.lat, p.lng, g.lat, g.lng) > r) return@forEachNear
            val t = times.minutes(p, g.pos(), campEnds)
            if (t <= maxMin) out += gi to t
        }
        return out.sortedBy { it.second }.take(k)
    }

    private fun emptyPlan(trip: Trip, msg: String) = Plan(
        tripHash = tripHash(trip), days = emptyList(), legDays = trip.legs.map { 0 },
        problems = listOf(Problem(0, Severity.ERROR, msg)), totalMiles = 0, totalDriveMin = 0, estimatedLegs = 0,
        computedAt = "",
    )

    // ------------------------------------------------------------------ one planning pass

    private class Spec(
        val day: Int, val seg: String, val off: Int, val label: String, val kind: DayKind,
        val visit: Int, val region: Int, val leg: Int,
    ) {
        var pinCamp = -1
        var pinGym = -1
    }

    private inner class Session(val trip: Trip, val soft: Boolean) {
        val tInit = System.nanoTime()
        /** Why this pass found no plan (for the user), and why the strict pass failed (soft pass only). */
        var failure: String = ""
        var hardFailure: String = ""
        val rules = trip.rules
        val stops = trip.stops
        val pad = 1.0 + rules.padPercent / 100.0
        val cap = rules.maxDriveMin.toDouble()
        val capLimit = if (soft) cap * 3 else cap
        val gymCap = rules.maxToGymMin.toDouble()
        // Soft mode would rather send you farther for the morning workout than break the daily driving limit.
        val gymLimit = if (soft) max(gymCap * 4, 240.0) else gymCap
        val m = if (soft) 14 else rules.maxNightsPerCamp.coerceIn(1, 14)
        val userMaxNights = rules.maxNightsPerCamp.coerceIn(1, 14)

        /** Extra cost of a stay that makes streak index [s]+1 (0-based) exceed the user's limit. */
        fun overstay(s: Int): Double = if (s + 2 > userMaxNights) 400.0 else 0.0
        val alpha: Double
        val movePen: Double
        val stayPen: Double

        init {
            when (rules.pace) {
                Pace.MOVE_DAILY -> { alpha = 0.04; movePen = 0.0; stayPen = 90.0 }
                Pace.BALANCED -> { alpha = 0.08; movePen = 45.0; stayPen = 0.0 }
                Pace.LINGER -> { alpha = 0.03; movePen = 150.0; stayPen = 0.0 }
            }
        }

        // ---- candidates
        val cand: List<Camp>
        val cLat: DoubleArray
        val cLng: DoubleArray
        val cGym: Array<IntArray> // indices into data.gyms
        val cGymT: Array<DoubleArray> // padded minutes camp -> gym
        val tierCost: DoubleArray
        /** Bit m-1 set = open in month m; 0 = unknown / year-round. */
        val openMonths: IntArray
        val n: Int
        val gymOv: Array<HashMap<Int, Double>?> = arrayOfNulls(data.gyms.size)
        val regions = HashMap<Int, BooleanArray>()

        init {
            val pinned = trip.pins.mapNotNull { it.campId }.filter { it !in trip.avoidCamps }.toSet()
            val legCrow = DoubleArray(stops.size - 1) { Geo.miles(stops[it].pos, stops[it + 1].pos) }
            val stayRadiusCrow = stops.map { if (it.anchored) times.maxCrowMiles(it.radiusMin / pad) else 0.0 }
            fun corridor(c: Camp): Boolean {
                for (i in legCrow.indices) {
                    val a = stops[i]
                    val b = stops[i + 1]
                    if (fastMiles(a.lat, a.lng, c.lat, c.lng) + fastMiles(c.lat, c.lng, b.lat, b.lng) <= legCrow[i] * 1.3 + 80) return true
                }
                for (k in stops.indices) if (stayRadiusCrow[k] > 0 && fastMiles(stops[k].lat, stops[k].lng, c.lat, c.lng) <= stayRadiusCrow[k]) return true
                return false
            }
            data class Raw(val c: Camp, val gyms: List<Pair<Int, Double>>, val score: Double, val pinned: Boolean)
            val raw = ArrayList<Raw>()
            for (c in data.camps) {
                val isPinned = c.id in pinned
                if (!isPinned && (c.id in trip.avoidCamps || !CampFacts.allowed(c, rules) || !corridor(c))) continue
                var gyms = gymsNear(c.pos, 1, gymLimit / pad, trip.avoidGyms, GYMS_PER_CAMP)
                if (gyms.isEmpty()) {
                    if (!isPinned) continue
                    gyms = gymsNear(c.pos, 1, 400.0, trip.avoidGyms, GYMS_PER_CAMP)
                    if (gyms.isEmpty()) continue
                }
                raw += Raw(c, gyms, TIER_COST[c.tier.coerceIn(1, 3)] + gyms[0].second, isPinned)
            }
            // Thin dense areas (the West has thousands) to the best couple of camps per grid cell.
            var kept: List<Raw> = raw
            var cell = 0.06
            while (kept.size > MAX_CANDIDATES && cell < 2.0) {
                val byCell = raw.groupBy { (floor(it.c.lat / cell).toLong() shl 32) xor floor(it.c.lng / cell).toLong() }
                kept = byCell.values.flatMap { group ->
                    val sorted = group.sortedBy { it.score }
                    sorted.take(2) + sorted.drop(2).filter { it.pinned }
                }
                cell *= 1.5
            }
            cand = kept.map { it.c }
            n = cand.size
            cLat = DoubleArray(n) { cand[it].lat }
            cLng = DoubleArray(n) { cand[it].lng }
            cGym = Array(n) { i -> kept[i].gyms.map { it.first }.toIntArray() }
            cGymT = Array(n) { i -> kept[i].gyms.map { it.second * pad }.toDoubleArray() }
            tierCost = DoubleArray(n) { TIER_COST[cand[it].tier.coerceIn(1, 3)] }
            openMonths = IntArray(n) { seasonMask(cand[it].season) }

            // Router results between a club and a candidate camp override the estimate in the inner loop.
            val gymKey = HashMap<String, Int>()
            data.gyms.forEachIndexed { i, g -> gymKey[RouteCache.pointKey(g.pos())] = i }
            val campKey = HashMap<String, Int>()
            cand.forEachIndexed { i, c -> campKey[RouteCache.pointKey(c.pos)] = i }
            for ((k, e) in times.cache.entries()) {
                val a = k.substringBefore('>')
                val b = k.substringAfter('>')
                val g = gymKey[a] ?: gymKey[b] ?: continue
                val c = campKey[b] ?: campKey[a] ?: continue
                (gymOv[g] ?: HashMap<Int, Double>().also { gymOv[g] = it })[c] = e.minutes
            }
        }

        /** Padded minutes from a club to a candidate camp. */
        fun tGC(g: Int, c: Int): Double {
            gymOv[g]?.get(c)?.let { return it * pad }
            val gy = data.gyms[g]
            return est(fastMiles(gy.lat, gy.lng, cLat[c], cLng[c]), 1)
        }

        fun est(crow: Double, campEnds: Int) = times.estimateFromDrive(EstTable.raw(crow), campEnds) * pad

        fun tPt(a: LatLng, b: LatLng, campEnds: Int) = times.minutes(a, b, campEnds) * pad

        fun gymPen(t: Double) = if (t > gymCap) 300 + 10 * (t - gymCap) else 0.0

        fun dayCost(drive: Double): Double {
            var c = drive + alpha * drive * drive / 60.0
            if (drive > cap) {
                // Grows faster than the overage so two slightly long days beat one very long one.
                val over = drive - cap
                c += 600 + 20 * over + 0.12 * over * over
            }
            return c
        }

        fun region(k: Int): BooleanArray = regions.getOrPut(k) {
            val s = stops[k]
            val mask = BooleanArray(n) { tPt(s.pos, LatLng(cLat[it], cLng[it]), 1) <= s.radiusMin }
            if (soft) {
                (0 until n).sortedBy { fastMiles(s.lat, s.lng, cLat[it], cLng[it]) }.take(5).forEach { mask[it] = true }
            }
            mask
        }

        // ---- neighbour lists: every camp reachable from camp a in one day (via one of a's morning clubs)
        private var nbB: Array<IntArray>? = null
        private var nbT: Array<FloatArray>? = null
        private var nbJ: Array<ByteArray>? = null
        val stayT = DoubleArray(n)
        val stayJ = IntArray(n)

        fun buildNeighbours() {
            if (nbB != null) return
            val grid = Grid(n, { cLat[it] }, { cLng[it] }, 1.0)
            val maxCrow = times.maxCrowMiles(capLimit / pad)
            val bs = arrayOfNulls<IntArray>(n)
            val ts = arrayOfNulls<FloatArray>(n)
            val js = arrayOfNulls<ByteArray>(n)
            val tb = IntList()
            val tt = FloatList()
            val tj = ByteList()
            for (a in 0 until n) {
                tb.clear(); tt.clear(); tj.clear()
                val gy = cGym[a]
                val gt = cGymT[a]
                grid.forEachNear(cLat[a], cLng[a], maxCrow) { b ->
                    if (b == a) return@forEachNear
                    val crow = fastMiles(cLat[a], cLng[a], cLat[b], cLng[b])
                    if (crow > maxCrow || est(crow, 2) > capLimit) return@forEachNear
                    var best = INF
                    var bestJ = 0
                    for (j in gy.indices) {
                        val t = gt[j] + tGC(gy[j], b) + gymPen(gt[j])
                        if (t < best) { best = t; bestJ = j }
                    }
                    val drive = best - gymPen(gt[bestJ])
                    if (drive <= capLimit) { tb.add(b); tt.add(drive.toFloat()); tj.add(bestJ.toByte()) }
                }
                bs[a] = tb.toArray(); ts[a] = tt.toArray(); js[a] = tj.toArray()
                var best = INF
                for (j in gy.indices) {
                    val back = gymOv[gy[j]]?.get(a)?.times(pad) ?: gt[j]
                    val t = gt[j] + back
                    if (t + gymPen(gt[j]) < best) { best = t + gymPen(gt[j]); stayT[a] = t; stayJ[a] = j }
                }
            }
            @Suppress("UNCHECKED_CAST")
            nbB = bs as Array<IntArray>
            @Suppress("UNCHECKED_CAST")
            nbT = ts as Array<FloatArray>
            @Suppress("UNCHECKED_CAST")
            nbJ = js as Array<ByteArray>
        }

        // ---- timeline

        /** Minutes from each club to point p, padded, computed lazily. */
        inner class ToPoint(val p: LatLng, val campEnds: Int) {
            private val cache = HashMap<Int, Double>()
            fun fromGym(g: Int): Double = cache.getOrPut(g) { tPt(data.gyms[g].pos(), p, campEnds) }
        }

        fun campPos(c: Int) = LatLng(cLat[c], cLng[c])

        /** Minimum minutes from stop V to an acceptable first night after visiting it (0 for the end). */
        fun arrivalTail(v: Int): Double {
            if (v == stops.lastIndex) return 0.0
            val p = stops[v].pos
            val mask = if (stops[v].anchored) region(v) else null
            var best = INF
            for (c in 0 until n) if (mask == null || mask[c]) best = min(best, tPt(p, campPos(c), 1))
            return best
        }

        fun fastest(leg: Int): Int {
            if (n == 0) return -1
            buildNeighbours()
            val v = leg + 1
            val vPos = stops[v].pos
            val toV = ToPoint(vPos, 0)
            val tail = arrivalTail(v)
            if (tail == INF) return -1
            // Days are counted against the real limit even when soft mode stretches it for the plan itself.
            fun canArriveFromCamp(a: Int): Boolean {
                for (j in cGym[a].indices) if (cGymT[a][j] + toV.fromGym(cGym[a][j]) + tail <= cap) return true
                return false
            }
            val visited = BooleanArray(n)
            var frontier = IntList()
            var used: Int
            val fromPoint = leg == 0 || !stops[leg].anchored
            if (fromPoint) {
                val p = stops[leg].pos
                val gyms = gymsNear(p, 0, gymLimit / pad, trip.avoidGyms, GYMS_PER_CAMP).ifEmpty { gymsNear(p, 0, 300.0, trip.avoidGyms, 2) }
                if (gyms.any { (g, t) -> t * pad + toV.fromGym(g) + tail <= cap }) return 1
                for (c in 0 until n) {
                    val ok = gyms.any { (g, t) -> t * pad + tGC(g, c) <= cap }
                    if (ok) { visited[c] = true; frontier.add(c) }
                }
                used = 1
            } else {
                val mask = region(leg)
                for (c in 0 until n) if (mask[c]) { visited[c] = true; frontier.add(c) }
                used = 0
            }
            val nb = nbB!!
            val nt = nbT!!
            while (frontier.size > 0 && used < 200) {
                for (i in 0 until frontier.size) if (canArriveFromCamp(frontier[i])) return used + 1
                val next = IntList()
                for (i in 0 until frontier.size) {
                    val a = frontier[i]
                    val bs = nb[a]
                    for (k in bs.indices) {
                        val b = bs[k]
                        if (!visited[b] && nt[a][k] <= cap) { visited[b] = true; next.add(b) }
                    }
                }
                frontier = next
                used++
            }
            return -1
        }

        val notes = ArrayList<Problem>()

        fun resolveLegDays(): IntArray? {
            val legs = trip.legs
            val days = IntArray(legs.size)
            val minDays = IntArray(legs.size)
            for (i in legs.indices) {
                if (legs[i].mode == LegMode.FIXED) { days[i] = legs[i].days; continue }
                val f = fastest(i).let { bfs ->
                    // When the rules can't all be met anyway, don't let a long chain of legal hops
                    // (e.g. a big detour around a gap) beat a direct route with a few long days.
                    if (soft && bfs > 0) minOf(bfs, estimateDays(i)) else bfs
                }
                if (f < 0) {
                    if (!soft) {
                        failure = "the leg to ${stops[i + 1].name} has a stretch with no camp within ${Planner.fmtMin(cap.toInt())} of the next"
                        return null
                    }
                    minDays[i] = estimateDays(i)
                } else minDays[i] = f
                days[i] = minDays[i]
            }
            val fill = legs.indices.filter { legs[it].mode == LegMode.FILL }
            if (fill.isNotEmpty()) {
                val fixedish = legs.indices.filter { legs[it].mode != LegMode.FILL }.sumOf { days[it] }
                val stays = stops.sumOf { it.stayDays }
                val available = trip.targetDays - fixedish - stays
                val need = fill.sumOf { minDays[it] }
                if (available < need) {
                    val total = fixedish + stays + need
                    notes += Problem(0, Severity.ERROR,
                        "These rules need at least $total days; the trip is set to ${trip.targetDays}.",
                        Fix(FixKind.LENGTHEN_TRIP, "Make it $total days", value = total))
                } else {
                    // Spread spare days in proportion to each leg's length.
                    val weights = fill.map { Geo.miles(stops[it].pos, stops[it + 1].pos).coerceAtLeast(1.0) }
                    val spare = available - need
                    val share = weights.map { it / weights.sum() * spare }
                    val base = share.map { floor(it).toInt() }
                    var left = spare - base.sum()
                    val order = share.indices.sortedByDescending { share[it] - base[it] }
                    val extra = IntArray(fill.size)
                    for (k in order) { if (left <= 0) break; extra[k]++; left-- }
                    fill.forEachIndexed { k, i -> days[i] = minDays[i] + base[k] + extra[k] }
                }
            }
            return days
        }

        /** Days for leg [i] from a distance estimate plus a day of slack (used when no legal chain exists). */
        fun estimateDays(i: Int): Int {
            val crow = Geo.miles(stops[i].pos, stops[i + 1].pos)
            return ceil(est(crow, 0) * 1.15 / cap).toInt().coerceAtLeast(1) + 1
        }

        fun buildSpecs(legDays: IntArray): List<Spec> {
            val out = ArrayList<Spec>()
            var day = 1
            for (i in trip.legs.indices) {
                val from = stops[i]
                val to = stops[i + 1]
                val final = i + 1 == stops.lastIndex
                val key = Trip.legKey(from, to)
                val label = if (final) "Home to ${to.name}" else "To ${to.name}"
                for (k in 0 until legDays[i]) {
                    val arrive = k == legDays[i] - 1
                    val kind = when { arrive && final -> DayKind.FINAL; arrive -> DayKind.ARRIVE; else -> DayKind.TRAVEL }
                    val region = if (arrive && !final && to.anchored) i + 1 else -1
                    out += Spec(day++, key, k, label, kind, if (arrive) i + 1 else -1, region, i)
                }
                if (!final && to.stayDays > 0) {
                    for (k in 0 until to.stayDays) out += Spec(day++, Trip.stayKey(to), k, "Around ${to.name}", DayKind.STAY, -1, i + 1, i + 1)
                }
            }
            val campIdx = HashMap<String, Int>().also { m -> cand.forEachIndexed { i, c -> m[c.id] = i } }
            val gymIdx = HashMap<String, Int>().also { m -> data.gyms.forEachIndexed { i, g -> m[g.id] = i } }
            for (p in trip.pins) {
                val s = out.firstOrNull { it.seg == p.seg && it.off == p.off } ?: continue
                p.campId?.let { id -> if (s.kind != DayKind.FINAL && id !in trip.avoidCamps) s.pinCamp = campIdx[id] ?: -1 }
                p.gymId?.let { id -> if (id !in trip.avoidGyms) s.pinGym = gymIdx[id] ?: -1 }
            }
            return out
        }

        fun run(): Plan? {
            if (n == 0) { failure = "no camps with a club nearby along the route"; lastTimings = "soft=$soft: no candidates"; return null }
            val t0 = System.nanoTime()
            buildNeighbours()
            val t1 = System.nanoTime()
            val legDays = resolveLegDays() ?: run { lastTimings = "soft=$soft cands=$n: a leg has no feasible path"; return null }
            val specs = buildSpecs(legDays)
            val dCount = specs.size
            val sCount = n * m
            val par = arrayOfNulls<IntArray>(dCount)
            val gymAt = arrayOfNulls<IntArray>(dCount)
            var cur = DoubleArray(sCount) { INF }
            var finalPrev = -1
            var finalGym = -1
            val startPos = stops.first().pos
            val nb = nbB!!
            val nt = nbT!!
            val nj = nbJ!!

            for (di in 0 until dCount) {
                val spec = specs[di]
                val monthBit = 1 shl (Dates.month(Dates.plusDays(trip.startDate, spec.day - 1)) - 1)
                // Tonight's cost of each camp: its tier plus a penalty if it's outside its season.
                val tierCost = DoubleArray(n) { c ->
                    this.tierCost[c] + if (openMonths[c] != 0 && openMonths[c] and monthBit == 0) SEASON_PENALTY else 0.0
                }
                val visitPos = if (spec.visit >= 0) stops[spec.visit].pos else null
                val toV = visitPos?.let { ToPoint(it, 0) }
                val mask = if (spec.region >= 0) region(spec.region) else null
                fun allowed(c: Int): Boolean = if (spec.pinCamp >= 0) c == spec.pinCamp else mask == null || mask[c]
                val tVC: DoubleArray? = if (visitPos != null && spec.kind != DayKind.FINAL) DoubleArray(n) { tPt(visitPos, campPos(it), 1) } else null

                if (spec.kind == DayKind.FINAL) {
                    // Last morning: camp -> club -> home.
                    var best = INF
                    if (di == 0) {
                        for ((g, t0) in startGyms(spec)) {
                            val drive = t0 + toV!!.fromGym(g)
                            val cost = dayCost(drive) + gymPen(t0)
                            if (cost < best) { best = cost; finalGym = g; finalPrev = -1 }
                        }
                    } else {
                        for (a in 0 until n) {
                            val (bp, bs) = bestPrev(cur, a)
                            if (bp == INF) continue
                            for ((g, tg) in morningGyms(a, spec)) {
                                val drive = tg + toV!!.fromGym(g)
                                if (drive > capLimit) continue
                                val cost = bp + dayCost(drive) + gymPen(tg)
                                if (cost < best) { best = cost; finalGym = g; finalPrev = a * m + bs }
                            }
                        }
                    }
                    if (best == INF) { lastTimings = "soft=$soft cands=$n: can't reach the end"; return null }
                    break
                }

                val next = DoubleArray(sCount) { INF }
                val p = IntArray(sCount) { -2 }
                val gAt = IntArray(sCount) { -1 }
                fun relax(idx: Int, cost: Double, from: Int, g: Int) {
                    if (cost < next[idx]) { next[idx] = cost; p[idx] = from; gAt[idx] = g }
                }

                if (di == 0) {
                    for ((g, t0) in startGyms(spec)) {
                        val head = t0 + (toV?.fromGym(g) ?: 0.0)
                        for (c in 0 until n) {
                            if (!allowed(c)) continue
                            val drive = head + (tVC?.get(c) ?: tGC(g, c))
                            if (drive > capLimit) continue
                            relax(c * m, dayCost(drive) + gymPen(t0) + tierCost[c], -1, g)
                        }
                    }
                } else if (visitPos != null || spec.pinGym >= 0) {
                    // Special day: a stop to visit or a pinned club; evaluate every pair directly.
                    for (a in 0 until n) {
                        val (bp, bs) = bestPrev(cur, a)
                        if (bp == INF) continue
                        for ((g, tg) in morningGyms(a, spec)) {
                            val head = tg + (toV?.fromGym(g) ?: 0.0)
                            if (head > capLimit) continue
                            val pen = gymPen(tg)
                            for (c in 0 until n) {
                                if (!allowed(c)) continue
                                val drive = head + (tVC?.get(c) ?: if (c == a) (gymOv[g]?.get(a)?.times(pad) ?: tg) else tGC(g, c))
                                if (drive > capLimit) continue
                                val dc = dayCost(drive) + pen + tierCost[c]
                                if (c == a) {
                                    for (s in 0 until m - 1) {
                                        val v = cur[a * m + s]
                                        if (v < INF) relax(a * m + s + 1, v + dc + stayPen + overstay(s), a * m + s, g)
                                    }
                                } else relax(c * m, bp + dc + movePen, a * m + bs, g)
                            }
                        }
                    }
                } else {
                    for (a in 0 until n) {
                        // stay another night
                        if (allowed(a)) {
                            val dc = dayCost(stayT[a]) + gymPen(cGymT[a][stayJ[a]]) + tierCost[a] + stayPen
                            for (s in 0 until m - 1) {
                                val v = cur[a * m + s]
                                if (v < INF) relax(a * m + s + 1, v + dc + overstay(s), a * m + s, cGym[a][stayJ[a]])
                            }
                        }
                        // move on
                        val (bp, bs) = bestPrev(cur, a)
                        if (bp == INF) continue
                        val bArr = nb[a]
                        val tArr = nt[a]
                        val jArr = nj[a]
                        for (k in bArr.indices) {
                            val b = bArr[k]
                            if (!allowed(b)) continue
                            val j = jArr[k].toInt()
                            val cost = bp + dayCost(tArr[k].toDouble()) + gymPen(cGymT[a][j]) + movePen + tierCost[b]
                            relax(b * m, cost, a * m + bs, cGym[a][j])
                        }
                    }
                }
                if (next.all { it == INF }) {
                    failure = when {
                        spec.region >= 0 -> "no camps within ${stops[spec.region].radiusMin} min of ${stops[spec.region].name} that fit day ${spec.day}"
                        spec.pinCamp >= 0 -> "the camp pinned on night ${spec.day} can't be reached within the limit"
                        else -> "no camp is within reach on day ${spec.day} (a gap between camps near ${nearestStopName(spec)})"
                    }
                    lastTimings = "soft=$soft cands=$n: stuck on day ${spec.day} (${spec.kind})"
                    return null
                }
                par[di] = p
                gymAt[di] = gAt
                cur = next
            }

            // ---- walk back
            val nightCamp = IntArray(dCount) { -1 }
            val morningGym = IntArray(dCount) { -1 }
            morningGym[dCount - 1] = finalGym
            var s = finalPrev
            for (di in dCount - 2 downTo 0) {
                nightCamp[di] = s / m
                morningGym[di] = gymAt[di]!![s]
                s = par[di]!![s]
            }
            val t2 = System.nanoTime()
            lastTimings = "cands=$n candidates=${(t0 - tInit) / 1_000_000}ms neighbours=${(t1 - t0) / 1_000_000}ms " +
                "dp=${(t2 - t1) / 1_000_000}ms pairs=${nbB!!.sumOf { it.size }}"
            return assemble(specs, legDays, nightCamp, morningGym, startPos)
        }

        fun nearestStopName(spec: Spec): String = stops.getOrNull(spec.leg + 1)?.name ?: stops.last().name

        fun bestPrev(cur: DoubleArray, a: Int): Pair<Double, Int> {
            var best = INF
            var bs = 0
            for (s in 0 until m) {
                val v = cur[a * m + s]
                if (v < best) { best = v; bs = s }
            }
            return best to bs
        }

        fun startGyms(spec: Spec): List<Pair<Int, Double>> {
            val p = stops.first().pos
            if (spec.pinGym >= 0) return listOf(spec.pinGym to tPt(p, data.gyms[spec.pinGym].pos(), 0))
            return gymsNear(p, 0, gymLimit / pad, trip.avoidGyms, GYMS_PER_CAMP).map { it.first to it.second * pad }
                .ifEmpty { gymsNear(p, 0, 400.0, trip.avoidGyms, 2).map { it.first to it.second * pad } }
        }

        fun morningGyms(a: Int, spec: Spec): List<Pair<Int, Double>> {
            if (spec.pinGym >= 0) return listOf(spec.pinGym to tPt(campPos(a), data.gyms[spec.pinGym].pos(), 1))
            return cGym[a].indices.map { cGym[a][it] to cGymT[a][it] }
        }

        fun assemble(specs: List<Spec>, legDays: IntArray, nightCamp: IntArray, morningGym: IntArray, start: LatLng): Plan {
            val drafts = specs.mapIndexed { di, spec ->
                Draft(
                    spec.day, spec.seg, spec.off, spec.label, spec.kind, spec.leg, data.gyms[morningGym[di]],
                    nightCamp[di].takeIf { it >= 0 }?.let { cand[it] }, if (spec.visit >= 0) stops[spec.visit] else null,
                    spec.pinCamp >= 0 && nightCamp[di] >= 0, spec.pinGym >= 0,
                )
            }
            val extra = ArrayList<Problem>(notes)
            if (soft) {
                val why = hardFailure.ifBlank { "the camps along this route are too far apart" }
                extra += Problem(0, Severity.WARN, "Some limits had to be stretched: $why. The days below that break a rule are marked.")
            }
            if (soft && rules.verifiedOnly) {
                extra += Problem(0, Severity.INFO, "Including free primitive sites gives the planner more options.",
                    Fix(FixKind.ALLOW_PRIMITIVE, "Include primitive sites"))
            }
            if (soft && rules.freeOnly) {
                extra += Problem(0, Severity.INFO, "Allowing paid sites (such as Pennsylvania's \$10-a-night state forest roadside sites) gives the planner more options.",
                    Fix(FixKind.ALLOW_PAID, "Allow paid sites"))
            }
            return finish(trip, drafts, legDays.toList(), extra)
        }
    }

    private class Draft(
        val day: Int, val seg: String, val off: Int, val label: String, val kind: DayKind, val leg: Int,
        val gym: Club, val camp: Camp?, val visit: Stop?, val campPinned: Boolean, val gymPinned: Boolean,
    )

    /** Re-derives drive legs, totals and day-level problems for the same choices (e.g. after routing). */
    fun recheck(tripIn: Trip, plan: Plan): Plan {
        val trip = tripIn.normalized()
        val drafts = plan.days.map { d ->
            Draft(
                d.day, d.seg, d.off, d.segLabel, d.dayKind, d.legIndex, data.gymById[d.gymId] ?: return plan,
                d.campId?.let { data.campById[it] ?: return plan }, trip.stops.firstOrNull { it.id == d.visitStopId },
                d.campPinned, d.gymPinned,
            )
        }
        val notes = plan.problems.filter { it.day == 0 && it.fix?.kind != FixKind.RETRY_ROUTING }
        return finish(trip, drafts, plan.legDays, notes)
    }

    private fun finish(trip: Trip, drafts: List<Draft>, legDays: List<Int>, notes: List<Problem>): Plan {
        val pad = 1 + trip.rules.padPercent / 100.0
        val cap = trip.rules.maxDriveMin
        val gymCap = trip.rules.maxToGymMin
        val days = ArrayList<PlanDay>()
        val problems = ArrayList<Problem>(notes)
        var prev: LatLng = trip.stops.first().pos
        var prevCamp: String? = null
        var miles = 0.0
        var drive = 0
        var estimated = 0
        for ((di, dr) in drafts.withIndex()) {
            val pts = ArrayList<Pair<LatLng, Int>>() // point, isCamp
            pts += prev to (if (di == 0) 0 else 1)
            pts += dr.gym.pos() to 0
            if (dr.visit != null) pts += dr.visit.pos to 0
            if (dr.camp != null) pts += dr.camp.pos to 1
            val legs = pts.zipWithNext().filter { (a, b) -> a.first != b.first }.map { (a, b) ->
                val known = times.known(a.first, b.first)
                DriveLeg(
                    a.first, b.first,
                    known?.minutes ?: times.minutes(a.first, b.first, a.second + b.second),
                    known?.miles ?: times.miles(a.first, b.first), known != null,
                )
            }
            val dMin = (legs.sumOf { it.minutes } * pad).roundToInt()
            val dMi = legs.sumOf { it.miles }
            estimated += legs.count { !it.verified }
            miles += dMi
            drive += dMin
            days += PlanDay(
                day = dr.day, date = Dates.plusDays(trip.startDate, dr.day - 1), seg = dr.seg, off = dr.off,
                segLabel = dr.label, kind = dr.kind.name, legIndex = dr.leg, gymId = dr.gym.id, campId = dr.camp?.id,
                visitStopId = dr.visit?.id, legs = legs, driveMin = dMin, miles = dMi.roundToInt(),
                stayedPut = dr.camp != null && dr.camp.id == prevCamp, campPinned = dr.campPinned, gymPinned = dr.gymPinned,
            )
            if (dMin > cap) {
                // A fastest/fixed leg just needs another day; on a leg that already has spare days the
                // cause is a gap between camps, which only a longer drive (or a different route) bridges.
                val legMode = trip.legs.getOrNull(dr.leg)?.mode
                val allow = (ceil(dMin / 15.0) * 15).toInt()
                val fix = if (legMode == LegMode.FILL) Fix(FixKind.RAISE_DRIVE_LIMIT, "Allow ${fmtMin(allow)} a day", value = allow)
                else Fix(FixKind.ADD_DAY_TO_LEG, "Add a day to “${dr.label}”", leg = dr.leg)
                problems += Problem(dr.day, Severity.ERROR, "Day ${dr.day} drives ${fmtMin(dMin)}, over the ${fmtMin(cap)} limit.", fix)
            }
            val toGym = (legs.firstOrNull()?.minutes ?: 0.0) * pad
            if (di > 0 && toGym > gymCap + 0.5) {
                val allow = (ceil(toGym / 15) * 15).toInt()
                problems += Problem(dr.day, Severity.WARN,
                    "Day ${dr.day}: the nearest usable Planet Fitness is ${toGym.roundToInt()} min from camp.",
                    Fix(FixKind.RAISE_GYM_LIMIT, "Allow $allow min", value = allow))
            }
            if (dr.camp != null) seasonWarning(dr.camp, days.last().date)?.let { problems += Problem(dr.day, Severity.WARN, "Night ${dr.day}: $it") }
            prev = dr.camp?.pos ?: prev
            prevCamp = dr.camp?.id
        }
        var runStart = 0
        for (i in 1..days.size) {
            val same = i < days.size && days[i].campId != null && days[i].campId == days[i - 1].campId
            if (!same) {
                val len = i - runStart
                if (days[runStart].campId != null && len > trip.rules.maxNightsPerCamp) {
                    problems += Problem(days[runStart].day, Severity.WARN,
                        "Nights ${days[runStart].day}–${days[i - 1].day} are all at one camp, more than your limit of ${trip.rules.maxNightsPerCamp}.")
                }
                runStart = i
            }
        }
        if (estimated > 0) {
            problems += Problem(0, Severity.INFO, "$estimated drive times are estimates until they're checked with the router.",
                Fix(FixKind.RETRY_ROUTING, "Check real drive times"))
        }
        return Plan(
            tripHash = tripHash(trip), days = days, legDays = legDays,
            problems = problems.sortedWith(compareBy({ it.severity != Severity.ERROR }, { it.severity != Severity.WARN }, { it.day })),
            totalMiles = miles.roundToInt(), totalDriveMin = drive, estimatedLegs = estimated, computedAt = "",
        )
    }

    companion object {
        val TIER_COST = doubleArrayOf(0.0, 0.0, 10.0, 30.0)

        /** Cost (in minutes of driving) of sleeping at a camp outside its listed season. */
        const val SEASON_PENALTY = 180.0

        /** "May 1 – Oct 31" -> bits for May..Oct; 0 when unknown or year-round. */
        fun seasonMask(season: String): Int {
            val parts = season.split('–', '—', '-').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size != 2) return 0
            val a = Dates.monthIndex(parts[0].filter { it.isLetter() })
            val b = Dates.monthIndex(parts[1].filter { it.isLetter() })
            if (a <= 0 || b <= 0) return 0
            var mask = 0
            var m = a
            while (true) {
                mask = mask or (1 shl (m - 1))
                if (m == b) break
                m = m % 12 + 1
            }
            return if (mask == 0xFFF) 0 else mask
        }

        fun fmtMin(min: Int): String = if (min < 60) "${min}m" else "${min / 60}h ${"%02d".format(min % 60)}m"

        fun tripHash(trip: Trip): Int = TripJson.encodeToString(Trip.serializer(), trip.normalized().copy(name = "")).hashCode()

        /** "May 1 – Oct 31" style seasons: warn when the night falls outside. */
        fun seasonWarning(camp: Camp, date: String): String? {
            val mask = seasonMask(camp.season)
            if (mask == 0 || mask and (1 shl (Dates.month(date) - 1)) != 0) return null
            return "${camp.name} is usually open ${camp.season}."
        }
    }
}

internal fun Club.pos() = LatLng(lat, lng)

/** Fast distance for pruning and estimates (equirectangular; accurate to ~1% below 500 mi). */
internal fun fastMiles(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val x = (lng2 - lng1) * cos(Math.toRadians((lat1 + lat2) * 0.5))
    val y = lat2 - lat1
    return sqrt(x * x + y * y) * 69.09
}

/** Precomputed [DriveTimes.rawEstimate] without camp ends, 0.25-mile steps. */
internal object EstTable {
    private const val STEP = 0.25
    private val table = DoubleArray(4001) { DriveTimes.rawEstimate(it * STEP, 0) }
    fun raw(crow: Double): Double {
        val x = crow / STEP
        val i = x.toInt()
        if (i >= table.size - 1) return DriveTimes.rawEstimate(crow, 0)
        val f = x - i
        return table[i] * (1 - f) + table[i + 1] * f
    }
}

/** Uniform lat/lng bucket grid over item indices. */
internal class Grid(size: Int, lat: (Int) -> Double, lng: (Int) -> Double, private val cell: Double) {
    private val buckets = HashMap<Long, IntList>()

    init {
        for (i in 0 until size) buckets.getOrPut(key(cy(lat(i)), cx(lng(i)))) { IntList() }.add(i)
    }

    private fun cy(lat: Double) = floor(lat / cell).toInt()
    private fun cx(lng: Double) = floor(lng / cell).toInt()
    private fun key(y: Int, x: Int) = (y.toLong() shl 32) xor (x.toLong() and 0xffffffffL)

    inline fun forEachNear(lat: Double, lng: Double, miles: Double, f: (Int) -> Unit) {
        val dy = ceil(miles / 69.0 / cellSize()).toInt()
        val dx = ceil(miles / (69.0 * max(0.2, cos(Math.toRadians(lat)))) / cellSize()).toInt()
        val y0 = floor(lat / cellSize()).toInt()
        val x0 = floor(lng / cellSize()).toInt()
        for (y in y0 - dy..y0 + dy) for (x in x0 - dx..x0 + dx) {
            val b = bucket(y, x) ?: continue
            for (k in 0 until b.size) f(b[k])
        }
    }

    fun cellSize() = cell
    fun bucket(y: Int, x: Int): IntList? = buckets[key(y, x)]
}

internal class IntList {
    private var a = IntArray(16)
    var size = 0
        private set

    fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
    fun clear() { size = 0 }
    fun toArray(): IntArray = a.copyOf(size)
}

internal class FloatList {
    private var a = FloatArray(16)
    private var size = 0
    fun add(v: Float) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    fun clear() { size = 0 }
    fun toArray(): FloatArray = a.copyOf(size)
}

internal class ByteList {
    private var a = ByteArray(16)
    private var size = 0
    fun add(v: Byte) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    fun clear() { size = 0 }
    fun toArray(): ByteArray = a.copyOf(size)
}
