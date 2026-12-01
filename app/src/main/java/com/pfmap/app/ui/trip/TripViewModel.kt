package com.pfmap.app.ui.trip

import android.app.Application
import android.location.Geocoder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pfmap.app.data.AppJson
import com.pfmap.app.data.Club
import com.pfmap.app.data.ClubRepository
import com.pfmap.app.data.Http
import com.pfmap.app.data.Settings
import com.pfmap.app.trip.Alternative
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.CampRepository
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.DefaultTrip
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.Fix
import com.pfmap.app.trip.FixKind
import com.pfmap.app.trip.Leg
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.LegMode
import com.pfmap.app.trip.OsrmRouter
import com.pfmap.app.trip.Pin
import com.pfmap.app.trip.Plan
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.RouteCache
import com.pfmap.app.trip.Rules
import com.pfmap.app.trip.Stop
import com.pfmap.app.trip.Trip
import com.pfmap.app.trip.TripData
import com.pfmap.app.trip.TripRefiner
import com.pfmap.app.trip.TripStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

data class TripUi(
    val trip: Trip? = null,
    val plan: Plan? = null,
    /** Progress text while planning / routing, null when idle. */
    val busy: String? = "Loading camps and clubs…",
    val selectedDay: Int? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val message: String? = null,
    val campCount: Int = 0,
    val importedCount: Int = 0,
    val campSource: String = "",
    /** Summary of what the last edit changed, e.g. "3 other days changed". */
    val diff: String? = null,
    val lines: List<DayLine> = emptyList(),
    val markers: List<TripMarker> = emptyList(),
)

data class PlaceResult(val name: String, val detail: String, val lat: Double, val lng: Double)

class TripViewModel(app: Application) : AndroidViewModel(app) {
    private val store = TripStore(app.filesDir)
    private val campsRepo = CampRepository(app)
    private val clubsRepo = ClubRepository(app)
    private val times = DriveTimes(RouteCache(store.loadRoutes().ifEmpty { campsRepo.bundledRoutes() }))
    private val router = OsrmRouter()
    private var data: TripData? = null
    private var planner: Planner? = null
    private var planJob: Job? = null

    private data class Snapshot(val trip: Trip, val plan: Plan?)
    private val undo = ArrayDeque<Snapshot>()
    private val redo = ArrayDeque<Snapshot>()

    private val _ui = MutableStateFlow(TripUi())
    val ui: StateFlow<TripUi> = _ui.asStateFlow()

    /** (camps passing the camp filters of [r], all camps). */
    fun campsPassing(r: Rules): Pair<Int, Int>? {
        val d = data ?: return null
        return d.camps.count { com.pfmap.app.trip.CampFacts.allowed(it, r) } to d.camps.size
    }

    /** Timed days of the current plan, for the calendar. */
    suspend fun calendarDays(): List<com.pfmap.app.wander.WanderDay> {
        val t = _ui.value.trip ?: return emptyList()
        val p = _ui.value.plan ?: return emptyList()
        val d = data ?: return emptyList()
        return withContext(Dispatchers.Default) { com.pfmap.app.wander.PlanCalendar.days(t, p, d) }
    }

    val camps: Map<String, Camp> get() = data?.campById.orEmpty()
    val clubs: Map<String, Club> get() = data?.gymById.orEmpty()
    val allClubs: List<Club> get() = data?.gyms.orEmpty()

    init {
        viewModelScope.launch {
            val campsFile = campsRepo.loadLocal()
            val clubsFile = clubsRepo.loadLocal()
            setData(campsFile?.camps.orEmpty(), clubsWithCustom(clubsFile?.clubs.orEmpty()), campsFile?.source.orEmpty())
            times.recalibrate()
            val today = Dates.fromEpochMillis(System.currentTimeMillis())
            val trip = store.loadTrip() ?: DefaultTrip.create(today).also { store.saveTrip(it) }
            val saved = store.loadPlan() ?: withContext(Dispatchers.IO) { campsRepo.bundledPlan(trip) }
            val valid = saved != null && saved.tripHash == Planner.tripHash(trip) && saved.days.all { d ->
                clubs.containsKey(d.gymId) && (d.campId == null || camps.containsKey(d.campId))
            }
            val plan = if (valid) saved else null
            val (lines, marks) = geometry(trip, plan)
            _ui.update { it.copy(trip = trip, plan = plan, busy = null, lines = lines, markers = marks) }
            if (!valid) replan()
            // Refresh the camp list in the background; re-plan only if it actually changed.
            campsRepo.checkForUpdate(campsFile)?.let { newer ->
                setData(newer.camps, clubsWithCustom(clubsFile?.clubs.orEmpty()), newer.source)
                toast("Camp list updated · ${newer.camps.size} camps")
                replan()
            }
        }
    }

    private var publishedClubs: List<Club> = emptyList()
    private var customIds: Set<String> = emptySet()

    private fun clubsWithCustom(published: List<Club>): List<Club> {
        publishedClubs = published
        val custom = Settings(getApplication()).customClubs
        customIds = custom.mapTo(HashSet()) { it.id }
        return Settings.withCustom(published, custom)
    }

    /** Picks up clubs added on the map (long-press) since the planner loaded, and re-plans if any changed. */
    fun refreshCustomClubs() {
        val d = data ?: return
        val now = Settings(getApplication()).customClubs.mapTo(HashSet()) { it.id }
        if (now == customIds) return
        setData(publishedCamps, clubsWithCustom(publishedClubs), _ui.value.campSource)
        replan()
    }

    private var publishedCamps: List<Camp> = emptyList()

    private fun setData(camps: List<Camp>, clubs: List<Club>, source: String) {
        publishedCamps = camps.filter { it.src != "mine" }
        val mine = store.loadMyCamps()
        val d = TripData(publishedCamps + mine, clubs)
        data = d
        planner = Planner(d, times)
        _ui.update { it.copy(campCount = publishedCamps.size, campSource = source, importedCount = mine.size) }
    }

    /** Adds camp spots from a GPX, KML or CSV file the user picked; they stay on this phone. */
    fun importCamps(uri: android.net.Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val name = uri.lastPathSegment.orEmpty()
                    val text = ctx.contentResolver.openInputStream(uri)!!.use { it.reader().readText() }
                    val found = com.pfmap.app.trip.CampImport.parse(name, text)
                    val merged = (store.loadMyCamps() + found).distinctBy { it.id }
                    store.saveMyCamps(merged)
                    found.size to merged.size
                }
            }
            result.onSuccess { (found, total) ->
                toast(if (found == 0) "No camp spots found in that file" else "Imported $found spots · $total of yours in total")
                if (found > 0) reloadCamps()
            }.onFailure { toast("Couldn't read that file: ${it.message ?: "unknown format"}") }
        }
    }

    fun clearImportedCamps() {
        store.saveMyCamps(emptyList())
        reloadCamps()
    }

    private fun reloadCamps() {
        val d = data ?: return
        setData(publishedCamps, d.gyms, _ui.value.campSource)
        replan()
    }

    // ------------------------------------------------------------------ planning

    /** Re-plans the current trip (debounced so quick successive edits plan once). */
    fun replan(debounceMs: Long = 0, previous: Plan? = null) {
        val trip = _ui.value.trip ?: return
        val p = planner ?: return
        planJob?.cancel()
        planJob = viewModelScope.launch {
            if (debounceMs > 0) delay(debounceMs)
            _ui.update { it.copy(busy = "Planning…") }
            val refiner = TripRefiner(p, times, router)
            val plan = withContext(Dispatchers.IO) {
                refiner.planAndVerify(trip, { msg -> _ui.update { it.copy(busy = msg) } })
            }
            store.savePlan(plan)
            withContext(Dispatchers.IO) { store.saveRoutes(times.cache.snapshot()) }
            val diff = previous?.let { diffText(it, plan) }
            val (lines, marks) = geometry(trip, plan)
            _ui.update { it.copy(plan = plan, busy = null, diff = diff, lines = lines, markers = marks) }
        }
    }

    /** Map geometry for a plan: each day's routed line plus camp, club and stop pins. */
    private fun geometry(trip: Trip, plan: Plan?): Pair<List<DayLine>, List<TripMarker>> {
        if (plan == null) return emptyList<DayLine>() to trip.stops.map { TripMarker("stop", 1, it.lat, it.lng, it.name.substringBefore(",")) }
        val lines = plan.days.map { d ->
            val pts = ArrayList<LatLng>()
            for (leg in d.legs) {
                val seg = times.cache.line(leg.from, leg.to) ?: listOf(leg.from, leg.to)
                if (pts.isNotEmpty() && seg.isNotEmpty() && pts.last() == seg.first()) pts.addAll(seg.drop(1)) else pts.addAll(seg)
            }
            DayLine(d.day, d.legIndex, pts, d.verified)
        }
        val marks = ArrayList<TripMarker>()
        val days = plan.days
        var i = 0
        while (i < days.size) {
            val c = days[i].campId
            if (c == null) { i++; continue }
            var j = i
            while (j + 1 < days.size && days[j + 1].campId == c) j++
            camps[c]?.let { marks += TripMarker("camp", days[i].day, it.lat, it.lng, if (j > i) "${days[i].day}–${days[j].day}" else "${days[i].day}") }
            i = j + 1
        }
        val seen = HashSet<String>()
        for (d in days) if (seen.add(d.gymId)) clubs[d.gymId]?.let { marks += TripMarker("gym", d.day, it.lat, it.lng, "") }
        for (s in trip.stops) {
            marks += TripMarker("stop", days.firstOrNull { it.visitStopId == s.id }?.day ?: 1, s.lat, s.lng, s.name.substringBefore(","))
        }
        return lines to marks
    }

    private fun diffText(old: Plan, new: Plan): String? {
        if (old.days.size != new.days.size) return "Timeline is now ${new.days.size} days"
        val changed = old.days.zip(new.days).count { (a, b) -> a.campId != b.campId || a.gymId != b.gymId }
        return when (changed) {
            0 -> null
            1 -> "1 day changed"
            else -> "$changed days changed"
        }
    }

    /** Applies an edit with undo, saves it, and re-plans. */
    fun edit(debounceMs: Long = 0, change: (Trip) -> Trip) {
        val s = _ui.value
        val old = s.trip ?: return
        val new = change(old).normalized()
        if (new == old) return
        undo.addLast(Snapshot(old, s.plan))
        while (undo.size > 50) undo.removeFirst()
        redo.clear()
        store.saveTrip(new)
        _ui.update { it.copy(trip = new, canUndo = true, canRedo = false) }
        replan(debounceMs, previous = s.plan)
    }

    fun undo() = restore(undo, redo)
    fun redo() = restore(redo, undo)

    private fun restore(from: ArrayDeque<Snapshot>, to: ArrayDeque<Snapshot>) {
        val snap = from.removeLastOrNull() ?: return
        val s = _ui.value
        s.trip?.let { to.addLast(Snapshot(it, s.plan)) }
        planJob?.cancel()
        store.saveTrip(snap.trip)
        val (lines, marks) = geometry(snap.trip, snap.plan)
        _ui.update {
            it.copy(trip = snap.trip, plan = snap.plan, busy = null, canUndo = undo.isNotEmpty(), canRedo = redo.isNotEmpty(),
                diff = null, lines = lines, markers = marks)
        }
        if (snap.plan == null || snap.plan.tripHash != Planner.tripHash(snap.trip)) replan() else snap.plan.let(store::savePlan)
    }

    fun reset() {
        val today = Dates.fromEpochMillis(System.currentTimeMillis())
        edit { DefaultTrip.create(today) }
    }

    fun select(day: Int?) = _ui.update { it.copy(selectedDay = day) }
    fun consumeMessage() = _ui.update { it.copy(message = null, diff = null) }
    private fun toast(m: String) = _ui.update { it.copy(message = m) }

    // ------------------------------------------------------------------ timeline + rules

    fun setStartDate(iso: String) = edit { it.copy(startDate = iso) }
    fun setTargetDays(n: Int) = edit(400) { it.copy(targetDays = n.coerceIn(2, 365)) }
    /** Renaming doesn't change the plan, so it skips undo and re-planning. */
    fun setName(name: String) {
        val t = _ui.value.trip ?: return
        val new = t.copy(name = name)
        store.saveTrip(new)
        _ui.update { it.copy(trip = new) }
    }
    fun setLeg(i: Int, leg: Leg) = edit(400) { t -> t.copy(legs = t.legs.mapIndexed { k, l -> if (k == i) leg else l }) }
    fun setRules(r: Rules) = edit(500) { it.copy(rules = r) }

    fun setStayDays(stopIndex: Int, days: Int) = edit(400) { t ->
        t.copy(stops = t.stops.mapIndexed { k, s -> if (k == stopIndex) s.copy(stayDays = days.coerceIn(0, 60)) else s })
    }

    fun setStopRadius(stopIndex: Int, min: Int) = edit(400) { t ->
        t.copy(stops = t.stops.mapIndexed { k, s -> if (k == stopIndex) s.copy(radiusMin = min.coerceIn(15, 240)) else s })
    }

    /** Inserts a new stop before [index] (default: just before the end). The new leg takes the old leg's mode. */
    fun addStop(place: PlaceResult, index: Int? = null) = edit { t ->
        val at = (index ?: t.stops.lastIndex).coerceIn(1, t.stops.lastIndex)
        val stop = Stop(UUID.randomUUID().toString().take(8), place.name, place.lat, place.lng, stayDays = 0)
        val legs = t.legs.toMutableList()
        val split = legs.getOrElse(at - 1) { Leg() }
        legs.add(at - 1, split)
        t.copy(stops = t.stops.toMutableList().apply { add(at, stop) }, legs = legs)
    }

    fun replaceStop(index: Int, place: PlaceResult) = edit { t ->
        t.copy(stops = t.stops.mapIndexed { k, s -> if (k == index) s.copy(name = place.name, lat = place.lat, lng = place.lng) else s })
    }

    fun removeStop(index: Int) = edit { t ->
        if (t.stops.size <= 2 || index <= 0 || index >= t.stops.lastIndex) return@edit t
        val legs = t.legs.toMutableList().apply { removeAt(index) }
        t.copy(stops = t.stops.toMutableList().apply { removeAt(index) }, legs = legs)
    }

    /** Moves a via stop one place earlier (-1) or later (+1) among the via stops. */
    fun moveStop(index: Int, dir: Int) = edit { t ->
        val j = index + dir
        if (index <= 0 || index >= t.stops.lastIndex || j <= 0 || j >= t.stops.lastIndex) return@edit t
        val stops = t.stops.toMutableList()
        stops[index] = t.stops[j]
        stops[j] = t.stops[index]
        t.copy(stops = stops)
    }

    // ------------------------------------------------------------------ individual nodes

    fun campAlternatives(day: Int): List<Alternative> {
        val s = _ui.value
        return planner?.campAlternatives(s.trip ?: return emptyList(), s.plan ?: return emptyList(), day).orEmpty()
    }

    fun gymAlternatives(day: Int): List<Alternative> {
        val s = _ui.value
        return planner?.gymAlternatives(s.trip ?: return emptyList(), s.plan ?: return emptyList(), day).orEmpty()
    }

    private fun pinFor(day: Int, change: (Pin) -> Pin?) = edit { t ->
        val d = _ui.value.plan?.days?.getOrNull(day - 1) ?: return@edit t
        val old = t.pins.firstOrNull { it.seg == d.seg && it.off == d.off } ?: Pin(d.seg, d.off)
        val new = change(old)?.takeIf { it.campId != null || it.gymId != null }
        t.copy(pins = t.pins.filterNot { it.seg == d.seg && it.off == d.off } + listOfNotNull(new))
    }

    fun chooseCamp(day: Int, campId: String) = pinFor(day) { it.copy(campId = campId) }
    fun chooseGym(day: Int, gymId: String) = pinFor(day) { it.copy(gymId = gymId) }
    fun pinDay(day: Int) {
        val d = _ui.value.plan?.days?.getOrNull(day - 1) ?: return
        pinFor(day) { it.copy(campId = d.campId, gymId = d.gymId) }
    }
    fun unpinDay(day: Int) = pinFor(day) { null }

    /** Keeps every choice up to and including [day] fixed so later edits only re-plan the rest. */
    fun lockThrough(day: Int) = edit { t ->
        val days = _ui.value.plan?.days?.take(day) ?: return@edit t
        val keep = t.pins.filterNot { p -> days.any { it.seg == p.seg && it.off == p.off } }
        t.copy(pins = keep + days.map { Pin(it.seg, it.off, it.campId, it.gymId) })
    }

    fun clearPins() = edit { it.copy(pins = emptyList()) }

    fun avoidCamp(id: String) = edit { t -> t.copy(avoidCamps = t.avoidCamps + id, pins = t.pins.map { if (it.campId == id) it.copy(campId = null) else it }) }
    fun avoidGym(id: String) = edit { t -> t.copy(avoidGyms = t.avoidGyms + id, pins = t.pins.map { if (it.gymId == id) it.copy(gymId = null) else it }) }
    fun clearAvoids() = edit { it.copy(avoidCamps = emptySet(), avoidGyms = emptySet()) }

    fun applyFix(fix: Fix) {
        val t = _ui.value.trip ?: return
        when (fix.kind) {
            FixKind.ADD_DAY_TO_LEG -> {
                val leg = t.legs.getOrNull(fix.leg) ?: return
                val current = _ui.value.plan?.legDays?.getOrNull(fix.leg) ?: leg.days
                when (leg.mode) {
                    LegMode.FILL -> edit { it.copy(targetDays = it.targetDays + 1) }
                    else -> setLeg(fix.leg, Leg(LegMode.FIXED, current + 1))
                }
            }
            FixKind.LENGTHEN_TRIP -> edit { it.copy(targetDays = fix.value) }
            FixKind.ALLOW_PRIMITIVE -> edit { it.copy(rules = it.rules.copy(verifiedOnly = false)) }
            FixKind.ALLOW_PAID -> edit { it.copy(rules = it.rules.copy(freeOnly = false)) }
            FixKind.RAISE_DRIVE_LIMIT -> edit { it.copy(rules = it.rules.copy(maxDriveMin = fix.value)) }
            FixKind.RAISE_GYM_LIMIT -> edit { it.copy(rules = it.rules.copy(maxToGymMin = fix.value)) }
            FixKind.RETRY_ROUTING -> replan()
        }
    }

    // ------------------------------------------------------------------ place search

    suspend fun searchPlaces(query: String): List<PlaceResult> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 2) return@withContext emptyList()
        val out = ArrayList<PlaceResult>()
        // Planet Fitness clubs by name/city.
        val words = q.lowercase().split(Regex("[\\s,]+")).filter { it.isNotBlank() }
        allClubs.asSequence().filter { c -> words.all { c.searchText.contains(it) } }.take(5).forEach { c ->
            out += PlaceResult(c.name, c.fullAddress, c.lat, c.lng)
        }
        out.addAll(0, geocode(q))
        out
    }

    @Suppress("DEPRECATION")
    private fun geocode(q: String): List<PlaceResult> {
        val ctx = getApplication<Application>()
        if (Geocoder.isPresent()) {
            runCatching {
                Geocoder(ctx, Locale.US).getFromLocationName(q, 6).orEmpty()
                    .filter { it.countryCode == null || it.countryCode == "US" }
                    .map { a ->
                        val name = listOfNotNull(a.featureName?.takeIf { f -> f != a.locality && f.any { !it.isDigit() } }, a.locality, a.adminArea)
                            .distinct().joinToString(", ").ifBlank { q }
                        PlaceResult(name, a.getAddressLine(0).orEmpty(), a.latitude, a.longitude)
                    }
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        // Fallback: OpenStreetMap Nominatim (light, user-initiated use only).
        return runCatching {
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&countrycodes=us&limit=6&q=" +
                URLEncoder.encode(q, "UTF-8")
            AppJson.parseToJsonElement(Http.get(url)).jsonArray.map { e ->
                val o = e.jsonObject
                val display = o["display_name"]!!.jsonPrimitive.content
                PlaceResult(
                    display.split(", ").take(2).joinToString(", "), display,
                    o["lat"]!!.jsonPrimitive.content.toDouble(), o["lon"]!!.jsonPrimitive.content.toDouble(),
                )
            }
        }.getOrDefault(emptyList())
    }
}
