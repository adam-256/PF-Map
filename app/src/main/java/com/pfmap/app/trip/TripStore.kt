package com.pfmap.app.trip

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File

/** The trip, its last plan and the router cache, saved as JSON in the app's private files. */
class TripStore(private val dir: File) {
    private val tripFile = File(dir, "trip.json")
    private val planFile = File(dir, "plan.json")
    private val routesFile = File(dir, "routes.json")
    private val myCampsFile = File(dir, "my_camps.json")
    private val routesSer = MapSerializer(String.serializer(), RouteEntry.serializer())

    fun loadTrip(): Trip? = read(tripFile) { TripJson.decodeFromString(Trip.serializer(), it) }
    fun saveTrip(t: Trip) = write(tripFile, TripJson.encodeToString(Trip.serializer(), t))

    fun loadPlan(): Plan? = read(planFile) { TripJson.decodeFromString(Plan.serializer(), it) }
    fun savePlan(p: Plan) = write(planFile, TripJson.encodeToString(Plan.serializer(), p))

    /** Camp spots the user imported from their own files (kept only on this phone). */
    fun loadMyCamps(): List<Camp> = read(myCampsFile) { TripJson.decodeFromString(ListSerializer(Camp.serializer()), it) }.orEmpty()
    fun saveMyCamps(c: List<Camp>) = write(myCampsFile, TripJson.encodeToString(ListSerializer(Camp.serializer()), c))

    fun loadRoutes(): Map<String, RouteEntry> = read(routesFile) { TripJson.decodeFromString(routesSer, it) }.orEmpty()
    fun saveRoutes(m: Map<String, RouteEntry>) = write(routesFile, TripJson.encodeToString(routesSer, m))

    private fun <T> read(f: File, parse: (String) -> T): T? = runCatching { parse(f.readText()) }.getOrNull()

    private fun write(f: File, text: String) {
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(f)
    }
}

object DefaultTrip {
    /** The trip this feature was built for; every part of it can be edited in the app. */
    fun create(today: String): Trip = Trip(
        name = "Syracuse → Albuquerque → Derry",
        startDate = nextSaturday(today),
        targetDays = 39,
        stops = listOf(
            Stop("syracuse", "Syracuse, NY", 43.0481, -76.1474),
            Stop("albuquerque", "Albuquerque, NM", 35.0844, -106.6504, stayDays = 3, radiusMin = 60),
            Stop("derry", "Derry, NH", 42.8806, -71.3273),
        ),
        // Outbound takes the spare days; the return is as quick as the 6-hour limit allows.
        legs = listOf(Leg(LegMode.FILL), Leg(LegMode.FASTEST)),
        rules = Rules(maxDriveMin = 360),
    )

    fun nextSaturday(today: String): String {
        val d = Dates.toEpochDay(today)
        val dow = Math.floorMod(d + 3, 7L) // 0 = Monday
        val add = Math.floorMod(5 - dow, 7L).let { if (it == 0L) 7L else it }
        return Dates.fromEpochDay(d + add)
    }
}
