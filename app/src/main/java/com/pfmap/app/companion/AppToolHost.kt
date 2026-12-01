package com.pfmap.app.companion

import android.content.Context
import android.location.Geocoder
import com.pfmap.app.data.Club
import com.pfmap.app.tools.CalendarState
import com.pfmap.app.tools.Found
import com.pfmap.app.tools.ToolHost
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.OsrmRouter
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Router
import com.pfmap.app.trip.TripData
import com.pfmap.app.trip.TripJson
import com.pfmap.app.trip.TripRefiner
import com.pfmap.app.trip.TripStore
import com.pfmap.app.wander.Composer
import com.pfmap.app.wander.Composition
import com.pfmap.app.wander.IndexedCatalog
import com.pfmap.app.wander.LayeredCatalog
import com.pfmap.app.wander.OpenMeteo
import com.pfmap.app.wander.PlaceCatalog
import java.io.File
import java.util.Locale

/** The shared trip tools, backed by the app's own data: the same tools external agents call. */
class AppToolHost(
    private val ctx: Context,
    override val clubs: List<Club>,
    private val camps: List<Camp>,
    override val times: DriveTimes,
    private val places: IndexedCatalog?,
) : ToolHost {
    private val store = TripStore(ctx.filesDir)
    private val home = File(ctx.filesDir, "companion-data").apply { mkdirs() }

    override val dataNote: String get() = "${clubs.size} clubs, ${camps.size} camps, ${places?.places?.size ?: 0} places"
    override val catalog: PlaceCatalog = LayeredCatalog(places, null)
    override val router: Router? = OsrmRouter()
    override val weather = OpenMeteo()

    override fun tripData(): TripData = TripData(camps.filter { it.src != "mine" } + store.loadMyCamps(), clubs)

    override fun composer(verify: Boolean, withWeather: Boolean): Composer {
        val data = tripData()
        val planWith: ((com.pfmap.app.trip.Trip) -> com.pfmap.app.trip.Plan)? =
            if (verify) { t -> TripRefiner(Planner(data, times), times, router).planAndVerify(t) } else null
        return Composer(data, times, catalog, if (withWeather) { p, d -> weather.day(p, d) } else null, planWith)
    }

    override fun saveRoutes(): Any? = runCatching { store.saveRoutes(times.cache.snapshot()) }

    @Suppress("DEPRECATION")
    override fun geocode(query: String, near: LatLng?): List<Found> {
        val out = ArrayList<Found>()
        if (Geocoder.isPresent()) runCatching {
            Geocoder(ctx, Locale.US).getFromLocationName(query, 5)?.forEach { a ->
                val label = (0..a.maxAddressLineIndex).joinToString(", ") { a.getAddressLine(it) }.ifBlank { a.featureName ?: query }
                out += Found(label, a.latitude, a.longitude, a.featureName ?: "place", "Android geocoder")
            }
        }
        if (out.isEmpty()) {
            places?.named(query.substringBefore(','), near, if (near != null) 400.0 else 5000.0)?.take(5)?.forEach { out += Found(it.name, it.lat, it.lng, it.kind, "places catalog") }
            val parts = query.split(',').map { it.trim() }
            val towns = clubs.filter { it.city.equals(parts.first(), true) && (parts.getOrNull(1) == null || it.state.equals(parts[1].take(2), true)) }
            if (towns.isNotEmpty()) out += Found("${towns.first().city}, ${towns.first().state}", towns.map { it.lat }.average(), towns.map { it.lng }.average(), "town", "club list")
        }
        return out
    }

    private val tripsDir = File(home, "trips")
    private val calDir = File(home, "calendars")

    override fun saveComposition(id: String, c: Composition) {
        tripsDir.mkdirs()
        File(tripsDir, "$id.json").writeText(TripJson.encodeToString(Composition.serializer(), c))
    }

    override fun loadComposition(id: String): Composition? =
        File(tripsDir, "$id.json").takeIf { it.isFile }?.let { runCatching { TripJson.decodeFromString(Composition.serializer(), it.readText()) }.getOrNull() }

    /** The most recently composed trip, if any (the companion's "current plan"). */
    fun latestComposition(): Composition? = tripsDir.listFiles()?.maxByOrNull { it.lastModified() }
        ?.let { runCatching { TripJson.decodeFromString(Composition.serializer(), it.readText()) }.getOrNull() }

    private fun slug(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "calendar" }

    override fun calendarState(name: String): CalendarState =
        File(calDir, "${slug(name)}.json").takeIf { it.isFile }?.let { runCatching { TripJson.decodeFromString(CalendarState.serializer(), it.readText()) }.getOrNull() }
            ?: CalendarState(name)

    override fun saveCalendar(state: CalendarState, ics: String): File {
        calDir.mkdirs()
        File(calDir, "${slug(state.name)}.json").writeText(TripJson.encodeToString(CalendarState.serializer(), state))
        return File(calDir, "${slug(state.name)}.ics").also { it.writeText(ics) }
    }

    override fun feedUrl(name: String): String? = null

    override fun refresh(): String = "The app refreshes its club, camp and place lists by itself."

    override fun importCamps(fileName: String, text: String, replace: Boolean): Pair<Int, Int> {
        val got = com.pfmap.app.trip.CampImport.parse(fileName, text)
        val mine = if (replace) got else (store.loadMyCamps() + got).distinctBy { it.id }
        store.saveMyCamps(mine)
        return got.size to mine.size
    }
}
