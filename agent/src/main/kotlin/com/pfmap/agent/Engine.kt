package com.pfmap.agent

import com.pfmap.app.data.AppJson
import com.pfmap.app.data.Club
import com.pfmap.app.data.ClubsFile
import com.pfmap.app.data.Http
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.CampsFile
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.Geo
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.OsrmRouter
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.RouteCache
import com.pfmap.app.trip.Trip
import com.pfmap.app.trip.TripData
import com.pfmap.app.trip.TripJson
import com.pfmap.app.trip.TripRefiner
import com.pfmap.app.trip.TripStore
import com.pfmap.app.wander.Composer
import com.pfmap.app.wander.Composition
import com.pfmap.app.wander.FileCache
import com.pfmap.app.wander.IndexedCatalog
import com.pfmap.app.wander.LayeredCatalog
import com.pfmap.app.wander.LiveCatalog
import com.pfmap.app.wander.OpenMeteo
import com.pfmap.app.wander.OverpassSource
import com.pfmap.app.wander.PlaceCatalog
import com.pfmap.app.wander.PlacesIO
import com.pfmap.app.wander.WikidataEnricher
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Everything the tools share: the club, camp and place catalogs, drive times (with the router cache
 * kept on disk), weather, and the trips and calendars the agent has made.
 */
class Engine(
    val home: File,
    private val log: (String) -> Unit = { System.err.println(it) },
    /** Live OpenStreetMap for regions the published catalog doesn't cover; off with CW_LIVE_PLACES=0. */
    private val liveEnabled: Boolean = System.getenv("CW_LIVE_PLACES") != "0",
) : com.pfmap.app.tools.ToolHost {
    @Volatile override var clubs: List<Club> = emptyList(); private set
    @Volatile var camps: List<Camp> = emptyList(); private set
    @Volatile var places: IndexedCatalog? = null; private set
    @Volatile override var dataNote: String = ""; private set

    private val store = TripStore(home)
    override val times = DriveTimes(RouteCache(store.loadRoutes()))
    override val router = OsrmRouter(userAgent = Http.userAgent)
    override val weather = OpenMeteo()
    private val live = LiveCatalog(OverpassSource(FileCache(File(home, "cache/overpass"))), WikidataEnricher(FileCache(File(home, "cache/wikidata"))))

    /** Base URL people reach this server at (set for `serve`); calendar feeds hang off it. */
    @Volatile var publicUrl: String = ""

    init {
        home.mkdirs()
        load()
    }

    override val catalog: PlaceCatalog get() = LayeredCatalog(places, if (liveEnabled) live else null)

    override fun tripData(): TripData = TripData(camps + myCamps(), clubs)

    private fun myCamps(): List<Camp> = store.loadMyCamps()

    /** Adds camp spots from a GPX, KML or CSV export; returns (added, total of yours). */
    override fun importCamps(fileName: String, text: String, replace: Boolean): Pair<Int, Int> {
        val got = com.pfmap.app.trip.CampImport.parse(fileName, text)
        val mine = if (replace) got else (store.loadMyCamps() + got).distinctBy { it.id }
        store.saveMyCamps(mine)
        return got.size to mine.size
    }

    override fun composer(verify: Boolean, withWeather: Boolean): Composer {
        val data = tripData()
        val planner = Planner(data, times)
        val planWith: ((Trip) -> com.pfmap.app.trip.Plan)? = if (verify) { t -> TripRefiner(planner, times, router).planAndVerify(t) } else null
        return Composer(data, times, catalog, if (withWeather) { p, d -> weather.day(p, d) } else null, planWith)
    }

    override fun saveRoutes() = runCatching { store.saveRoutes(times.cache.snapshot()) }

    // ---------------------------------------------------------------- data files

    private fun open(name: String): Pair<InputStream, String>? {
        File(home, name).takeIf { it.isFile && it.length() > 0 }?.let { return it.inputStream() to "downloaded ${it.lastModified().let { t -> com.pfmap.app.trip.Dates.fromEpochMillis(t) }}" }
        javaClass.getResourceAsStream("/cw-data/$name")?.let { return it to "bundled" }
        // Running from a checkout: the repo's data folder.
        listOf(File("data", name), File("../data", name)).firstOrNull { it.isFile }?.let { return it.inputStream() to "repository copy" }
        return null
    }

    fun load() {
        val notes = ArrayList<String>()
        open("clubs.json")?.let { (s, src) ->
            clubs = s.use { AppJson.decodeFromString(ClubsFile.serializer(), it.readBytes().toString(Charsets.UTF_8)).clubs }
            notes += "${clubs.size} clubs ($src)"
        }
        open("camps.json")?.let { (s, src) ->
            camps = s.use { TripJson.decodeFromString(CampsFile.serializer(), it.readBytes().toString(Charsets.UTF_8)).camps }
            notes += "${camps.size} camps ($src)"
        }
        open("places.json.gz")?.let { (s, src) ->
            val pf = runCatching { PlacesIO.read(s) }.getOrNull()
            if (pf != null) {
                places = IndexedCatalog(com.pfmap.app.wander.PlaceBuilder.dedupe(pf.places), "OpenStreetMap + Wikidata catalog ${pf.version}")
                notes += "${pf.places.size} places ($src)"
            }
        }
        if (places == null) notes += "no places catalog yet" + if (liveEnabled) " (using live OpenStreetMap)" else ""
        dataNote = notes.joinToString(", ")
        log("Data: $dataNote")
    }

    /**
     * Fetch the newest published lists. Sources, in order: CW_DATA_URL (a folder URL), the repository's
     * data releases, then the data folder of the default branch (or CW_DATA_BRANCH).
     */
    override fun refresh(): String {
        val repo = System.getenv("CW_DATA_REPO") ?: "adam-256/pf-map"
        val branch = System.getenv("CW_DATA_BRANCH")
        val files = listOf("clubs.json" to "clubs-data", "camps.json" to "camps-data", "places.json.gz" to "places-data")
        val report = ArrayList<String>()
        for ((name, release) in files) {
            val urls = buildList {
                System.getenv("CW_DATA_URL")?.let { add(it.trimEnd('/') + "/" + name) }
                if (branch != null) add("https://raw.githubusercontent.com/$repo/$branch/data/$name")
                add("https://github.com/$repo/releases/download/$release/$name")
                add("https://raw.githubusercontent.com/$repo/HEAD/data/$name")
            }
            var done = false
            for (u in urls) {
                val bytes = runCatching { Http.getBytes(u, timeoutMs = 60_000) }.getOrNull() ?: continue
                if (bytes.size < 200) continue
                val f = File(home, name)
                val tmp = File(home, "$name.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(f)
                report += "$name ${bytes.size / 1024} KiB from $u"
                done = true
                break
            }
            if (!done) report += "$name: no source reachable (kept the current copy)"
        }
        load()
        return report.joinToString("\n") + "\nNow: $dataNote"
    }

    // ---------------------------------------------------------------- places by name and geocoding


    /** A town, address or landmark -> coordinates. Nominatim first, then the catalogs. */
    override fun geocode(query: String, near: LatLng?): List<com.pfmap.app.tools.Found> {
        val out = ArrayList<com.pfmap.app.tools.Found>()
        runCatching {
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=5&countrycodes=us,ca&q=" + URLEncoder.encode(query, "UTF-8")
            for (e in TripJson.parseToJsonElement(Http.get(url, timeoutMs = 12_000)).jsonArray) {
                val o = e.jsonObject
                val lat = o["lat"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: continue
                val lng = o["lon"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: continue
                out += com.pfmap.app.tools.Found(o["display_name"]?.jsonPrimitive?.contentOrNull ?: query, lat, lng,
                    listOfNotNull(o["category"]?.jsonPrimitive?.contentOrNull, o["type"]?.jsonPrimitive?.contentOrNull).joinToString("/"), "OpenStreetMap Nominatim")
            }
        }
        if (out.isNotEmpty()) return out
        // Offline fallbacks: a named place in the catalog, then a town that has a club.
        runCatching { places?.named(query.substringBefore(','), near, if (near != null) 400.0 else 5000.0) }.getOrNull().orEmpty().take(5).forEach {
            out += com.pfmap.app.tools.Found(it.name, it.lat, it.lng, it.kind, "places catalog")
        }
        val parts = query.split(',').map { it.trim() }
        val city = parts.first().lowercase()
        val state = parts.getOrNull(1)?.uppercase()?.take(2)
        val towns = clubs.filter { it.city.equals(city, true) && (state == null || it.state.equals(state, true)) }
        if (towns.isNotEmpty()) {
            val lat = towns.map { it.lat }.average()
            val lng = towns.map { it.lng }.average()
            out += com.pfmap.app.tools.Found("${towns.first().city}, ${towns.first().state}", lat, lng, "town (centre of its Planet Fitness clubs)", "club list")
        }
        return out
    }

    // ---------------------------------------------------------------- trips and calendars

    private val tripsDir = File(home, "trips")
    private val calDir = File(home, "calendars")

    override fun saveComposition(id: String, c: Composition) {
        tripsDir.mkdirs()
        File(tripsDir, "$id.json").writeText(TripJson.encodeToString(Composition.serializer(), c))
    }

    override fun loadComposition(id: String): Composition? =
        File(tripsDir, "$id.json").takeIf { it.isFile }?.let { runCatching { TripJson.decodeFromString(Composition.serializer(), it.readText()) }.getOrNull() }


    fun slug(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "calendar" }

    override fun calendarState(name: String): com.pfmap.app.tools.CalendarState =
        File(calDir, "${slug(name)}.json").takeIf { it.isFile }?.let { runCatching { TripJson.decodeFromString(com.pfmap.app.tools.CalendarState.serializer(), it.readText()) }.getOrNull() }
            ?: com.pfmap.app.tools.CalendarState(name)

    override fun saveCalendar(state: com.pfmap.app.tools.CalendarState, ics: String): File {
        calDir.mkdirs()
        File(calDir, "${slug(state.name)}.json").writeText(TripJson.encodeToString(com.pfmap.app.tools.CalendarState.serializer(), state))
        val f = File(calDir, "${slug(state.name)}.ics")
        f.writeText(ics)
        return f
    }

    fun calendarFile(slug: String): File? = File(calDir, "$slug.ics").takeIf { it.isFile }

    /** Secret path segment for calendar feeds, so a feed URL can be shared with a calendar app without the API token. */
    val feedToken: String by lazy {
        val f = File(home, "feed-token")
        f.takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null } ?: ByteArray(12).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }.also { f.writeText(it) }
    }

    override fun feedUrl(name: String): String? = publicUrl.trimEnd('/').ifBlank { null }?.let { "$it/cal/$feedToken/${slug(name)}.ics" }

    companion object {
        fun defaultHome(): File = System.getenv("CW_HOME")?.let { File(it) } ?: File(System.getProperty("user.home"), ".cloud-wandering")
    }
}
