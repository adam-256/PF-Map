package com.pfmap.app.trip

import com.pfmap.app.data.Club
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic world: towns every ~40 miles along a parallel, each with a club and two camps nearby. */
class PlannerTest {
    private val towns = (0..60).map { i -> LatLng(40.0, -100.0 + i * 0.75) } // ~0.75° lng ≈ 39 mi at 40°N
    private val gyms = towns.mapIndexed { i, p -> Club(id = "g$i", name = "Planet Fitness Town $i", lat = p.lat, lng = p.lng) }
    private val camps = towns.flatMapIndexed { i, p ->
        listOf(
            Camp("c$i-a", "Camp $i A", p.lat + 0.12, p.lng + 0.05, tier = 1, src = "usfs", road = 20),
            Camp("c$i-b", "Camp $i B", p.lat - 0.15, p.lng - 0.08, tier = 3, src = "osm", road = 30, fee = "free", vehicle = "yes"),
        )
    }
    private val data = TripData(camps, gyms)

    private fun trip(target: Int = 20, stay: Int = 2, ret: LegMode = LegMode.FASTEST) = Trip(
        startDate = "2027-05-01",
        targetDays = target,
        stops = listOf(
            Stop("s", "Start", towns[0].lat, towns[0].lng),
            Stop("m", "Middle", towns[40].lat, towns[40].lng, stayDays = stay),
            Stop("e", "End", towns[5].lat, towns[5].lng),
        ),
        legs = listOf(Leg(LegMode.FILL), Leg(ret)),
    )

    private fun check(plan: Plan, t: Trip) {
        assertTrue(plan.problems.toString(), plan.problems.none { it.severity == Severity.ERROR })
        assertEquals(t.targetDays, plan.days.size)
        plan.days.forEachIndexed { i, d ->
            assertEquals(i + 1, d.day)
            assertTrue("day ${d.day} drive ${d.driveMin}", d.driveMin <= t.rules.maxDriveMin)
            assertTrue(data.gymById.containsKey(d.gymId))
            if (i < plan.days.lastIndex) assertTrue(data.campById.containsKey(d.campId)) else assertEquals(null, d.campId)
        }
        // max nights in a row at one camp
        var run = 1
        for (i in 1 until plan.days.size - 1) {
            run = if (plan.days[i].campId == plan.days[i - 1].campId) run + 1 else 1
            assertTrue("streak $run", run <= t.rules.maxNightsPerCamp)
        }
    }

    @Test fun plansWholeTimelineWithinLimits() {
        val t = trip()
        val plan = Planner(data, DriveTimes()).plan(t)
        check(plan, t)
        // Leg 2 is "fastest": ~1,370 mi of towns -> a handful of days, the rest goes to leg 1.
        assertEquals(t.targetDays, plan.legDays.sum() + 2)
        assertTrue(plan.legDays[1] < plan.legDays[0])
        assertEquals("2027-05-01", plan.days.first().date)
        assertEquals("2027-05-20", plan.days.last().date)
    }

    @Test fun fastestLegIsActuallyMinimal() {
        val t = trip()
        val planner = Planner(data, DriveTimes())
        val fast = planner.fastestDays(t, 1)
        val shorter = t.copy(legs = listOf(Leg(LegMode.FILL), Leg(LegMode.FIXED, fast - 1)))
        val p = planner.plan(shorter)
        assertTrue("fewer days than fastest should break the limit", p.problems.any { it.severity != Severity.INFO })
    }

    @Test fun stayDaysUseCampsNearTheStop() {
        val t = trip(stay = 3)
        val plan = Planner(data, DriveTimes()).plan(t)
        check(plan, t)
        val stayNights = plan.days.filter { it.dayKind == DayKind.STAY || (it.dayKind == DayKind.ARRIVE) }
        assertEquals(4, stayNights.size)
        for (d in stayNights) {
            val c = data.campById[d.campId]!!
            assertTrue(Geo.miles(c.pos, towns[40]) < 60)
        }
    }

    @Test fun pinsAndAvoidsAreHonoured() {
        val t0 = trip()
        val planner = Planner(data, DriveTimes())
        val p0 = planner.plan(t0)
        val d5 = p0.days[4]
        val other = camps.first { it.id != d5.campId && Geo.miles(it.pos, data.campById[d5.campId]!!.pos) < 80 }
        val t1 = t0.copy(pins = listOf(Pin(d5.seg, d5.off, campId = other.id)))
        val p1 = planner.plan(t1)
        assertEquals(other.id, p1.days[4].campId)
        assertTrue(p1.days[4].campPinned)

        val avoided = p0.days.mapNotNull { it.campId }.toSet()
        val t2 = t0.copy(avoidCamps = avoided)
        val p2 = planner.plan(t2)
        assertTrue(p2.days.none { it.campId in avoided })
        assertNotEquals(p0.days.map { it.campId }, p2.days.map { it.campId })
    }

    @Test fun reportsInfeasibleTimeline() {
        val t = trip(target = 6)
        val plan = Planner(data, DriveTimes()).plan(t)
        assertTrue(plan.problems.any { it.fix?.kind == FixKind.LENGTHEN_TRIP })
        assertTrue(plan.days.isNotEmpty())
    }

    @Test fun alternativesIncludeCurrentAndAreRanked() {
        val t = trip()
        val planner = Planner(data, DriveTimes())
        val plan = planner.plan(t)
        val alts = planner.campAlternatives(t, plan, 3)
        assertTrue(alts.size > 1)
        assertTrue(alts.any { it.current })
        val gyms = planner.gymAlternatives(t, plan, 3)
        assertTrue(gyms.any { it.current })
    }

    @Test fun refinerUsesRouterTimes() {
        // A fake router that says every drive takes 30% longer than the estimate.
        val times = DriveTimes()
        val router = object : Router {
            override fun route(points: List<LatLng>) = points.zipWithNext().map { (a, b) ->
                val est = DriveTimes.rawEstimate(Geo.miles(a, b), 0)
                RouteEntry(est * 1.3, DriveTimes.roadMiles(Geo.miles(a, b)))
            }
        }
        val t = trip()
        val plan = TripRefiner(Planner(data, times), times, router).planAndVerify(t)
        assertTrue("factor ${times.factor}", times.factor > 1.1)
        assertTrue(plan.days.all { it.driveMin <= t.rules.maxDriveMin })
        assertEquals(0, plan.estimatedLegs)
    }

    @Test fun polylineRoundTrip() {
        val pts = listOf(LatLng(38.5, -120.2), LatLng(40.7, -120.95), LatLng(43.252, -126.453))
        val enc = OsrmRouter.encodePolyline(pts)
        assertEquals("_p~iF~ps|U_ulLnnqC_mqNvxq`@", enc)
        assertEquals(pts, Geo.decodePolyline(enc))
    }

    @Test fun pointKeyMatchesFormat() {
        for (v in listOf(43.04812, -76.14745, 35.08449999, -106.65045, 12.3456789)) {
            val p = LatLng(v, -v)
            assertEquals(String.format(java.util.Locale.US, "%.4f,%.4f", p.lat, p.lng), RouteCache.pointKey(p))
        }
    }

    @Test fun datesWork() {
        assertEquals("2027-03-01", Dates.plusDays("2027-02-28", 1))
        assertEquals("2028-02-29", Dates.plusDays("2028-02-28", 1))
        assertEquals("Sat May 1", Dates.short("2027-05-01"))
        assertEquals(5, Dates.month("2027-05-01"))
        assertEquals("2026-12-05", DefaultTrip.nextSaturday("2026-11-28")) // a Saturday -> the next one
        assertEquals("2026-12-05", DefaultTrip.nextSaturday("2026-12-01"))
    }

    @Test fun seasonWarnings() {
        val c = Camp("x", "X", 0.0, 0.0, season = "May 15 – Oct 15")
        assertTrue(Planner.seasonWarning(c, "2026-12-10") != null)
        assertEquals(null, Planner.seasonWarning(c, "2027-06-10"))
        assertEquals(null, Planner.seasonWarning(c.copy(season = "Year-round"), "2026-12-10"))
        assertEquals(null, Planner.seasonWarning(c.copy(season = "Nov 1 – Mar 31"), "2026-12-10"))
    }

    @Test fun splitByDistanceMatchesLegs() {
        val line = (0..100).map { LatLng(40.0, -100.0 + it * 0.01) }
        val total = (1..100).sumOf { Geo.miles(line[it - 1], line[it]) }
        val parts = OsrmRouter.splitByDistance(line, listOf(total * 0.3, total * 0.7))
        assertEquals(2, parts.size)
        assertTrue(kotlin.math.abs(parts[0].size - 31) <= 1)
        assertEquals(line.last(), parts[1].last())
    }
}
