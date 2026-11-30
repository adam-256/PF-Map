package com.pfmap.app.trip

import com.pfmap.app.data.Club
import com.pfmap.app.data.ClubsFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Plans the default Syracuse -> Albuquerque -> Derry trip against the real bundled data.
 *
 * Offline (normal test runs) it checks that the planner finds a complete plan from estimates.
 * With TRIP_REPORT=<path> (CI, which can reach the OSRM router) it also verifies every drive with
 * the router and writes {trip, plan, routes, camps, clubs} to that path; the app seeds its route
 * cache from data/default-trip.json so the first plan opens with real drive times.
 */
class DefaultTripReportTest {
    @Serializable
    data class Report(
        val trip: Trip,
        val plan: Plan,
        val camps: List<Camp>,
        val clubs: List<Club>,
        val factor: Double,
        val routes: Map<String, RouteEntry>,
    )

    private fun load(): TripData? {
        val root = listOf(File("../data"), File("data")).firstOrNull { File(it, "camps.json").exists() } ?: return null
        val camps = TripJson.decodeFromString(CampsFile.serializer(), File(root, "camps.json").readText()).camps
        val clubs = TripJson.decodeFromString(ClubsFile.serializer(), File(root, "clubs.json").readText()).clubs
        return TripData(camps, clubs)
    }

    @Test fun defaultTripPlansFromBundledData() {
        val data = load()
        assumeTrue("no data/camps.json yet", data != null)
        val trip = DefaultTrip.create("2026-11-28")
        val t0 = System.currentTimeMillis()
        val plan = Planner(data!!, DriveTimes()).plan(trip)
        val ms = System.currentTimeMillis() - t0
        println("Planned ${plan.days.size} days in $ms ms; legs ${plan.legDays}; problems: ${plan.problems.map { it.message }}")
        assertTrue(plan.days.size == 39)
    }

    @Test fun writeVerifiedReport() {
        val out = System.getenv("TRIP_REPORT")
        assumeTrue("set TRIP_REPORT to write the verified report", !out.isNullOrBlank())
        val data = load()!!
        val prior = File(out!!).takeIf { it.exists() }?.let {
            runCatching { TripJson.decodeFromString(Report.serializer(), it.readText()).routes }.getOrNull()
        }.orEmpty()
        val times = DriveTimes(RouteCache(prior))
        times.recalibrate()
        val trip = DefaultTrip.create(System.getenv("TRIP_TODAY") ?: "2026-11-28")
        val planner = Planner(data, times)
        val refiner = TripRefiner(planner, times, OsrmRouter(userAgent = "pf-map-ci/1.0 (trip planner test)"))
        val plan = refiner.planAndVerify(trip, { println(it) }, rounds = 8)
        println("last pass: ${planner.lastTimings}")
        val usedCamps = plan.days.mapNotNull { it.campId }.distinct().map { data.campById.getValue(it) }
        val usedClubs = plan.days.map { it.gymId }.distinct().map { data.gymById.getValue(it) }
        // Keep only routes the plan uses (plus their reverse lookups) so the bundled file stays small.
        val keys = plan.days.flatMap { it.legs }.flatMap { listOf(RouteCache.key(it.from, it.to), RouteCache.key(it.to, it.from)) }.toSet()
        val routes = times.cache.snapshot().filterKeys { it in keys }
        val report = Report(trip, plan, usedCamps, usedClubs, times.factor, routes)
        File(out).apply { parentFile?.mkdirs() }.writeText(TripJson.encodeToString(Report.serializer(), report))
        println(Itin.text(trip, plan, data))
        println("calibration factor ${times.factor}, ${routes.size} routes kept")
    }

    /** Same shape as the in-app share text (that one lives in the Android UI layer). */
    private object Itin {
        fun text(trip: Trip, plan: Plan, data: TripData) = buildString {
            appendLine("${trip.name}: ${plan.days.size} days, ${plan.totalMiles} mi, ${plan.totalDriveMin / 60} h; legs ${plan.legDays}")
            for (d in plan.days) {
                val c = d.campId?.let { data.campById[it] }
                appendLine(
                    "Day %2d %s %-24s %5s %4d mi | %s -> %s".format(
                        d.day, d.date, d.segLabel.take(24), Planner.fmtMin(d.driveMin), d.miles,
                        data.gymById[d.gymId]?.name, c?.let { "${it.name} [${it.src}/t${it.tier}] ${it.area}" } ?: "ARRIVE",
                    ),
                )
            }
            plan.problems.forEach { appendLine("! ${it.severity} day ${it.day}: ${it.message}") }
        }
    }

    @Suppress("unused")
    private val routesSer = MapSerializer(String.serializer(), RouteEntry.serializer())
}
