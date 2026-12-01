package com.pfmap.app.wander

import com.pfmap.app.data.Club
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.TripData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerTest {
    private val start = LatLng(42.10, -75.92)
    private val end = LatLng(41.00, -79.00)
    private fun lerp(f: Double) = LatLng(start.lat + (end.lat - start.lat) * f, start.lng + (end.lng - start.lng) * f)

    private fun world(gymOffsetDeg: Double = 0.05): Triple<TripData, IndexedCatalog, List<Place>> {
        val places = ArrayList<Place>()
        val camps = ArrayList<Camp>()
        val clubs = ArrayList<Club>()
        var n = 0
        for ((k, f) in listOf(0.0, 0.25, 0.5, 0.75, 1.0).withIndex()) {
            val c = lerp(f)
            // The middle area is the rich one: rocks, gorges, mossy natural areas.
            val count = if (k == 2) 9 else if (k == 0) 0 else 2
            for (i in 0 until count) {
                val p = LatLng(c.lat + 0.02 * (i % 3), c.lng + 0.02 * (i / 3))
                val subj = when (i % 3) { 0 -> mapOf("rocks" to 1.0, "moss" to 0.45); 1 -> mapOf("gorge" to 1.0, "moss" to 0.5); else -> mapOf("moss" to 0.9) }
                places += Place("osm:n${++n}", "Place $k-$i", p.lat, p.lng, "rock formation", subj, fame = if (i == 0) 4 else 0, quality = 0.6)
            }
            camps += Camp("camp$k", "Camp $k", c.lat + 0.03, c.lng - 0.03, tier = 1, src = "usfs", road = 25)
            camps += Camp("camp${k}b", "Camp ${k}b", c.lat - 0.03, c.lng + 0.03, tier = 1, src = "usfs", road = 25)
            clubs += Club("pf$k", "Planet Fitness Town$k", city = "Town$k", state = if (k == 0) "NY" else "PA",
                lat = c.lat + gymOffsetDeg, lng = c.lng + gymOffsetDeg)
        }
        return Triple(TripData(camps, clubs), IndexedCatalog(places), places)
    }

    private val taste = Taste(likes = mapOf("rocks" to 1.0, "moss" to 1.0, "gorge" to 0.8, "fields" to 0.6), gems = 0.6)

    private fun intent(rec: Boolean) = Intent(
        start = NamedPoint("Binghamton, NY", start.lat, start.lng),
        end = NamedPoint("Far end", end.lat, end.lng),
        startDate = "2026-12-05", // a Saturday
        days = 6,
        taste = taste,
        maxDriveMin = 200,
        work = WorkPlan(weeklyHours = 35.0),
        recBlocks = if (rec) listOf(RecBlock(listOf("MON", "TUE"), minPlaces = 6)) else emptyList(),
    )

    @Test fun composesTimedDaysWithShowersAfterWalksAndWork() {
        val (data, cat, _) = world()
        val c = Composer(data, DriveTimes(), cat).compose(intent(rec = false))
        assertEquals(6, c.days.size)
        assertEquals(listOf("Saturday", "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday"), c.days.map { it.weekday })
        for (d in c.days) {
            assertTrue("day ${d.day} should have a camp", d.camp != null)
            assertTrue("day ${d.day} should work: ${d.workMin}", d.workMin >= 4 * 60)
            val shower = d.events.firstOrNull { it.kind == "shower" }
            assertTrue("day ${d.day} needs a shower", shower != null)
            // Morning walks come before the shower.
            d.events.filter { it.kind == "outing" && it.startUtc < shower!!.startUtc }.forEach { assertTrue(it.endUtc <= shower!!.startUtc) }
        }
        assertTrue("some walks happen", c.days.sumOf { it.outings.size } >= 4)
        assertTrue(c.summary, c.summary.contains("Day 1"))
        val ics = Ics.compose(c)
        assertTrue(ics.startsWith("BEGIN:VCALENDAR\r\n"))
        assertTrue(ics.contains("X-WR-CALNAME:Cloud Wandering"))
        assertEquals(ics.split("BEGIN:VEVENT").size - 1, c.days.size + c.days.sumOf { it.events.size })
        assertTrue(ics.lines().all { it.toByteArray().size <= 76 })
    }

    @Test fun takesTheRecreationBlockInTheRichAreaWithAnEveningShower() {
        val (data, cat, _) = world()
        val c = Composer(data, DriveTimes(), cat).compose(intent(rec = true))
        val mon = c.days.first { it.weekday == "Monday" }
        val tue = c.days.first { it.weekday == "Tuesday" }
        assertEquals(c.choice, "recreation", mon.mode)
        assertEquals("recreation", tue.mode)
        assertEquals(mon.area, tue.area)
        assertTrue("rich area: ${mon.area}", mon.area.contains("Place 2-"))
        assertEquals(0, mon.workMin)
        assertEquals(0, tue.workMin)
        assertTrue("no shower Monday", mon.events.none { it.kind == "shower" })
        val sh = tue.events.single { it.kind == "shower" }
        assertTrue("Tuesday's shower is in the evening", sh.start >= "15:00")
        // The week's 35 hours move onto the remaining days (and the days outside the trip).
        assertTrue(c.days.filter { it.mode != "recreation" }.all { it.workMin >= 5 * 60 })
        assertTrue(c.alternatives.any { it.startsWith("Move on every day") })
    }

    @Test fun farClubMeansMorningsAroundTheBlock() {
        // Clubs ~70 km from every area: an evening detour doesn't make sense.
        val (data, cat, _) = world(gymOffsetDeg = 0.45)
        val i = intent(rec = true).copy(maxToGymMin = 90, campRadiusMin = 40)
        val c = Composer(data, DriveTimes(), cat).compose(i)
        val mon = c.days.first { it.weekday == "Monday" }
        val tue = c.days.first { it.weekday == "Tuesday" }
        if (mon.mode == "recreation") {
            assertTrue("Monday showers first thing", mon.events.any { it.kind == "shower" })
            assertTrue("no shower Tuesday", tue.events.none { it.kind == "shower" })
            assertTrue(c.problems.any { it.contains("more than 40 min") })
        }
    }

    @Test fun headingWithoutEndStillComposes() {
        val (data, cat, _) = world()
        val c = Composer(data, DriveTimes(), cat).compose(intent(rec = false).copy(end = null, heading = "southwest", days = 3))
        assertEquals(3, c.days.size)
        assertTrue(c.days.all { it.camp != null })
    }

    @Test fun planCalendarTimesAPlannerTrip() {
        val (data, _, _) = world()
        val trip = com.pfmap.app.trip.Trip(startDate = "2026-12-05", targetDays = 3,
            stops = listOf(com.pfmap.app.trip.Stop("s", "Start", start.lat, start.lng), com.pfmap.app.trip.Stop("e", "End", end.lat, end.lng)),
            legs = listOf(com.pfmap.app.trip.Leg(com.pfmap.app.trip.LegMode.FILL)),
            rules = com.pfmap.app.trip.Rules(maxDriveMin = 240, maxToGymMin = 60))
        val plan = com.pfmap.app.trip.Planner(data, DriveTimes()).plan(trip)
        val days = PlanCalendar.days(trip, plan, data)
        assertEquals(plan.days.size, days.size)
        assertTrue(days.all { d -> d.events.any { it.kind == "shower" } })
        assertTrue(days.dropLast(1).all { d -> d.events.any { it.kind == "camp" } })
        assertTrue(days.last().events.none { it.kind == "camp" })
        val ics = Ics.calendar("Cloud Wandering", days, "t")
        assertTrue(ics.contains("SUMMARY:Planet Fitness · Town"))
    }

    @Test fun exploreRanksTheRichRegionFirst() {
        val (data, cat, _) = world()
        val ops = Composer(data, DriveTimes(), cat).explore(NamedPoint("Binghamton, NY", start.lat, start.lng), 400.0, taste)
        assertTrue(ops.isNotEmpty())
        assertTrue(ops.first().name, ops.first().name.contains("Place 2-"))
        assertTrue(ops.first().goodPlaces >= 6)
        assertTrue(ops.first().camps >= 1 && ops.first().gymMin >= 0)
    }
}
