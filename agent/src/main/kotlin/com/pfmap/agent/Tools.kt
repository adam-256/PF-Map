package com.pfmap.agent

import com.pfmap.app.data.Club
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.Geo
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Trip
import com.pfmap.app.trip.TripJson
import com.pfmap.app.trip.TripRefiner
import com.pfmap.app.wander.Composition
import com.pfmap.app.wander.Ics
import com.pfmap.app.wander.Intent
import com.pfmap.app.wander.Ranking
import com.pfmap.app.wander.Subjects
import com.pfmap.app.wander.Sun
import com.pfmap.app.wander.Taste
import com.pfmap.app.wander.Zones
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.math.roundToInt

/** What a tool returns: text for the model to read, and the same facts as JSON for programs. */
class ToolResult(val text: String, val data: JsonElement? = null, val isError: Boolean = false)

class ToolError(message: String) : Exception(message)

class Tool(val name: String, val title: String, val description: String, val inputSchema: JsonObject, val run: (JsonObject) -> ToolResult)

// ---------------------------------------------------------------- schema helpers

private fun str(desc: String, enum: List<String>? = null) = buildJsonObject {
    put("type", "string"); put("description", desc)
    if (enum != null) put("enum", JsonArray(enum.map { JsonPrimitive(it) }))
}
private fun num(desc: String) = buildJsonObject { put("type", "number"); put("description", desc) }
private fun int(desc: String) = buildJsonObject { put("type", "integer"); put("description", desc) }
private fun bool(desc: String) = buildJsonObject { put("type", "boolean"); put("description", desc) }
private fun arr(items: JsonObject, desc: String) = buildJsonObject { put("type", "array"); put("description", desc); put("items", items) }
private fun obj(desc: String?, required: List<String>, vararg props: Pair<String, JsonObject>) = buildJsonObject {
    put("type", "object")
    if (desc != null) put("description", desc)
    put("properties", JsonObject(props.toMap()))
    if (required.isNotEmpty()) put("required", JsonArray(required.map { JsonPrimitive(it) }))
}
private fun dict(desc: String, values: JsonObject) = buildJsonObject { put("type", "object"); put("description", desc); put("additionalProperties", values) }

private val pointSchema = obj("A point from geocode or find_places.", listOf("lat", "lng"), "lat" to num("Latitude"), "lng" to num("Longitude"))
private val namedPointSchema = obj("A named point from geocode or find_places (never guessed).", listOf("name", "lat", "lng"),
    "name" to str("Display name"), "lat" to num("Latitude"), "lng" to num("Longitude"))

private val subjectKeys = Subjects.ALL.joinToString(", ") { it.key }

private val tasteSchema = obj(
    "Taste as weights over subjects ($subjectKeys). Build it from what the person loves; see the subjects tool.",
    emptyList(),
    "likes" to dict("Subject key -> weight from -1 (avoid) to 1 (love). Unlisted subjects count 0.", num("weight")),
    "gems" to num("0 = famous sights only, 1 = hidden gems only. 0.5 balances."),
    "lowEffort" to bool("True when they don't hike for exercise's sake: long walks without payoff along the way are marked down."),
    "keywords" to arr(str("word"), "Name words that delight (e.g. rocks, ledges, hemlock)."),
    "avoidKeywords" to arr(str("word"), "Name words to avoid."),
)

private val intentSchema = obj(
    "The trip intent: who, where, when, taste and constraints. Fill what the person said; leave the rest to defaults.",
    listOf("start", "startDate"),
    "title" to str("Trip title (calendar event prefix). Default 'Cloud Wandering'."),
    "start" to namedPointSchema,
    "end" to namedPointSchema,
    "heading" to str("Direction of travel when there's no end, e.g. 'southwest' or '225'."),
    "endIsHome" to bool("True if the end is home: the last day arrives there instead of camping."),
    "startDate" to str("First morning, yyyy-MM-dd."),
    "days" to int("Number of days (mornings). 'A few days' = 3-5."),
    "taste" to tasteSchema,
    "mustSee" to arr(str("Place id (osm:…) from find_places, or an exact name"), "Places that must be included, e.g. a spot they mentioned."),
    "avoid" to arr(str("Place id or name"), "Places never to route to."),
    "maxDriveMin" to int("Limit on driving per day in minutes (default 180)."),
    "corridorKm" to num("How far either side of the route to look for places, km (default 40)."),
    "campRadiusMin" to int("Camp within this many minutes of the next morning's area (default 35)."),
    "maxToGymMin" to int("A Planet Fitness within this many minutes of each camp (default 45)."),
    "verifiedCampsOnly" to bool("Only official or explicitly dispersed camps (no OSM primitive spots)."),
    "driveInOnly" to bool("Only camps a car drives to, not park-and-walk (default true)."),
    "vehicleOnly" to bool("Only camps where sleeping in a motor vehicle is allowed (default true)."),
    "freeOnly" to bool("Only free camps (default true; e.g. Pennsylvania state forest roadside sites cost \$10-15 a night)."),
    "work" to obj("Paid work to fit in.", emptyList(),
        "label" to str("Name of the work, e.g. DoorDash."),
        "weeklyHours" to num("Hours per Monday–Sunday week; 0 = none."),
        "maxDailyHours" to num("Most hours in one day (default 9)."),
        "offDays" to arr(str("MON..SUN"), "Weekdays never worked."),
        "offTripDaysCount" to bool("True (default): days of the week outside the trip carry their share of the weekly hours.")),
    "shower" to obj("Daily shower at Planet Fitness.", emptyList(),
        "timing" to str("Default timing.", listOf("after_outing", "first_thing", "evening")),
        "minutes" to int("Minutes at the club (default 40).")),
    "recBlocks" to arr(obj(null, listOf("days"),
        "days" to arr(str("MON..SUN"), "Consecutive weekdays given entirely to recreation, e.g. [MON, TUE]."),
        "minPlaces" to int("Only when an area has at least this many good places (default 6)."),
        "shower" to str("Shower plan during the block.", listOf("evening_last_day", "mornings_around", "daily")),
        "maxDetourMin" to int("For evening_last_day: if the nearest club is farther than this, shower the first morning and the morning after instead (default 40).")),
        "Whole days that may go to recreation when one area is rich enough; each block is taken all-or-nothing."),
    "overrides" to arr(obj(null, listOf("date"), "date" to str("yyyy-MM-dd"), "workHours" to num("Hours that day"),
        "recreation" to bool("Whole day of recreation"), "shower" to str("Shower that day", listOf("after_outing", "first_thing", "evening", "none"))),
        "Per-date changes."),
    "earliestStart" to str("Earliest start of a morning, HH:mm (default: start of golden hour, not before 06:00)."),
)

// ---------------------------------------------------------------- tools

class Tools(private val engine: Engine) {
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.dbl(k: String) = this[k]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.booleanOrNull
    private fun JsonObject.point(k: String): LatLng? = (this[k] as? JsonObject)?.let { o ->
        val lat = o.dbl("lat") ?: return null
        val lng = o.dbl("lng") ?: o.dbl("lon") ?: return null
        LatLng(lat, lng)
    }
    private fun req(o: JsonObject, k: String): LatLng = o.point(k) ?: throw ToolError("'$k' needs {lat, lng}")

    val all: List<Tool> = listOf(
        Tool("subjects", "Subjects and taste",
            "The subjects places are classified into, with what each covers. Call first when turning someone's taste into Taste weights " +
                "(e.g. 'the rockiest places' -> rocks 1, summit 0.7, quarry 0.8; 'fungi, lichen and moss for macro' -> moss 1; 'walking through fields' -> fields 0.8; " +
                "'along gorges' -> gorge 0.9; 'not hiking for exercise' -> lowEffort true).",
            obj(null, emptyList())) { _ ->
            val text = "Subjects (use these keys in taste.likes):\n" + Subjects.ALL.joinToString("\n") { "- ${it.key}: ${it.label} — ${it.blurb} (typical visit ${it.dwellMin} min, walk ${it.walk})" } +
                "\n\nData: ${engine.dataNote}. Places come from ${engine.catalog.about}."
            ToolResult(text, TripJson.encodeToJsonElement(ListSerializer(com.pfmap.app.wander.SubjectDef.serializer()), Subjects.ALL))
        },

        Tool("geocode", "Find a town or address",
            "Coordinates for a town, address or landmark ('Binghamton, NY'). Use it for start/end points; never invent coordinates.",
            obj(null, listOf("query"), "query" to str("What to look up"), "near" to pointSchema)) { a ->
            val q = a.str("query") ?: throw ToolError("query is required")
            val hits = engine.geocode(q, a.point("near"))
            if (hits.isEmpty()) throw ToolError("Nothing found for '$q'.")
            ToolResult(hits.joinToString("\n") { "${it.name} — ${"%.5f".format(it.lat)}, ${"%.5f".format(it.lng)} (${it.type}; ${it.source})" },
                TripJson.encodeToJsonElement(ListSerializer(Engine.Found.serializer()), hits))
        },

        Tool("find_places", "Find places worth a stop",
            "Places (rock formations, gorges, waterfalls, mossy old growth, meadows, overlooks, old quarries…) near a point or along a path, ranked for a taste. " +
                "Each has an id usable in intent.mustSee, whether it's a must-see (well known) or a hidden gem, and why it ranks. " +
                "Pass 'name' to look a specific place up (e.g. \"Bilger's Rocks\").",
            obj(null, emptyList(),
                "near" to pointSchema,
                "along" to arr(pointSchema, "A path (start, waypoints, end) to search along instead of around one point."),
                "radiusKm" to num("Search radius (default 30; along a path, either side)."),
                "name" to str("Look up places by name instead of ranking."),
                "taste" to tasteSchema,
                "subjects" to arr(str("subject key"), "Only places strong (>= 0.5) in one of these subjects."),
                "limit" to int("Most results (default 25)."))) { a ->
            val radius = a.dbl("radiusKm") ?: 30.0
            val limit = (a.int("limit") ?: 25).coerceIn(1, 200)
            val near = a.point("near")
            val name = a.str("name")
            val taste = (a["taste"] as? JsonObject)?.let { TripJson.decodeFromJsonElement(Taste.serializer(), it) } ?: Taste()
            val places = if (name != null) {
                engine.catalog.named(name, near, if (near != null) radius.coerceAtLeast(100.0) else 5000.0)
            } else {
                val path = (a["along"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let { o -> LatLng(o.dbl("lat") ?: return@mapNotNull null, o.dbl("lng") ?: return@mapNotNull null) } }
                    ?.takeIf { it.isNotEmpty() } ?: listOf(near ?: throw ToolError("Give 'near', 'along' or 'name'."))
                engine.catalog.along(path, radius)
            }
            val keys = (a["subjects"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
            val ranked = Ranking.rank(places.filter { p -> keys == null || keys.any { (p.subjects[it] ?: 0.0) >= 0.5 } }, taste)
                .let { if (name != null) places.map { p -> ranked1(p, taste) } else it }
                .take(limit)
            val text = if (ranked.isEmpty()) "No places found (${engine.catalog.about})." else ranked.joinToString("\n") { s ->
                val p = s.place
                val dist = near?.let { " · ${(Geo.miles(it, p.pos)).roundToInt()} mi" } ?: ""
                "- ${p.name} [${p.id}] score ${"%.2f".format(s.score)} · ${s.why}$dist · ${"%.4f".format(p.lat)}, ${"%.4f".format(p.lng)}" +
                    (if (p.description.isNotBlank()) " — ${p.description}" else "")
            }
            ToolResult(text, TripJson.encodeToJsonElement(ListSerializer(com.pfmap.app.wander.ScoredPlace.serializer()), ranked))
        },

        Tool("explore", "Explore regions",
            "The broad first step: regions within reach of a point ranked by what a full day there is worth for a taste, each with its best " +
                "places, must-sees, drive time, nearest Planet Fitness and camp count. Use it to suggest where to head, where an end point could be, " +
                "or which area deserves whole recreation days.",
            obj(null, listOf("near"), "near" to namedPointSchema, "radiusKm" to num("How far to look (default 200)."), "taste" to tasteSchema,
                "limit" to int("Most regions (default 10)."))) { a ->
            val o = a["near"] as? JsonObject ?: throw ToolError("near is required")
            val center = com.pfmap.app.wander.NamedPoint(o.str("name") ?: "start", o.dbl("lat") ?: throw ToolError("near.lat"), o.dbl("lng") ?: throw ToolError("near.lng"))
            val taste = (a["taste"] as? JsonObject)?.let { TripJson.decodeFromJsonElement(Taste.serializer(), it) } ?: Taste()
            val ops = engine.composer(verify = false, withWeather = false).explore(center, (a.dbl("radiusKm") ?: 200.0).coerceIn(10.0, 600.0), taste,
                limit = (a.int("limit") ?: 10).coerceIn(1, 30))
            val text = if (ops.isEmpty()) "No regions with places for this taste (and a camp and club in reach) within range." else ops.joinToString("\n") { r ->
                "- ${r.name.removePrefix("around ").replaceFirstChar { it.uppercase() }} (${"%.4f".format(r.lat)}, ${"%.4f".format(r.lng)}): day score ${"%.2f".format(r.dayScore)}, " +
                    "${r.goodPlaces} good places, ${Planner.fmtMin(r.driveMinFromStart)} away; best: ${r.top.take(4).joinToString(", ")}" +
                    (if (r.mustSees.isNotEmpty()) "; must-see: ${r.mustSees.joinToString(", ")}" else "") +
                    "; ${r.camps} camps; PF ${r.nearestGym} ~${r.gymMin} min"
            }
            ToolResult(text, TripJson.encodeToJsonElement(ListSerializer(com.pfmap.app.wander.Opportunity.serializer()), ops))
        },

        Tool("find_camps", "Find drive-in dispersed camps",
            "Drive-in dispersed camping areas (USFS, BLM designated roads, national-forest roads open to cars, OpenStreetMap) near a point, with the nearest Planet Fitness to each.",
            obj(null, listOf("near"), "near" to pointSchema, "radiusKm" to num("Radius (default 40)"),
                "verifiedOnly" to bool("Only official / explicitly dispersed sites"),
                "driveInOnly" to bool("Only sites a car drives to (default true)"),
                "vehicleOnly" to bool("Only sites where sleeping in a vehicle is allowed (default true)"),
                "freeOnly" to bool("Only free sites (default true)"), "limit" to int("Most results (default 15)"))) { a ->
            val p = req(a, "near")
            val radiusMi = (a.dbl("radiusKm") ?: 40.0) / 1.609
            val rules = com.pfmap.app.trip.Rules(verifiedOnly = a.bool("verifiedOnly") == true, driveInOnly = a.bool("driveInOnly") != false,
                vehicleOnly = a.bool("vehicleOnly") != false, freeOnly = a.bool("freeOnly") != false)
            val camps = engine.tripData().camps.filter { com.pfmap.app.trip.CampFacts.allowed(it, rules) && Geo.miles(p, it.pos) <= radiusMi }
                .sortedWith(compareBy<Camp> { it.tier }.thenBy { Geo.miles(p, it.pos) }).take((a.int("limit") ?: 15).coerceIn(1, 100))
            val rows = camps.map { c ->
                val g = nearestGym(c.pos)
                val gm = g?.let { (engine.times.minutes(c.pos, LatLng(it.lat, it.lng), 1) * 1.1).roundToInt() }
                buildJsonObject {
                    put("id", c.id); put("name", c.name); put("lat", c.lat); put("lng", c.lng); put("tier", c.tier); put("source", c.sourceLabel)
                    put("place", c.place); put("season", c.season); put("note", c.note); put("url", c.url)
                    put("facts", com.pfmap.app.trip.CampFacts.summary(c))
                    put("milesAway", (Geo.miles(p, c.pos) * 10).roundToInt() / 10.0)
                    g?.let { put("nearestGym", it.name); put("gymAddress", it.fullAddress); put("gymDriveMin", gm) }
                }
            }
            val text = if (camps.isEmpty()) "No camps within ${(radiusMi * 1.609).roundToInt()} km." else camps.zip(rows).joinToString("\n") { (c, r) ->
                "- ${c.name} [${c.id}] · ${c.sourceLabel}${if (c.place.isNotBlank()) " · ${c.place}" else ""} · ${(Geo.miles(p, c.pos)).roundToInt()} mi away · ${com.pfmap.app.trip.CampFacts.summary(c)}" +
                    (r["nearestGym"]?.jsonPrimitive?.contentOrNull?.let { " · nearest PF: $it (~${r["gymDriveMin"]} min)" } ?: "")
            }
            ToolResult(text, JsonArray(rows))
        },

        Tool("find_gyms", "Find Planet Fitness clubs",
            "Planet Fitness clubs near a point, nearest first, with address and hours.",
            obj(null, listOf("near"), "near" to pointSchema, "radiusKm" to num("Radius (default 60)"), "limit" to int("Most results (default 10)"))) { a ->
            val p = req(a, "near")
            val r = (a.dbl("radiusKm") ?: 60.0) / 1.609
            val gyms = engine.clubs.filter { Geo.miles(p.lat, p.lng, it.lat, it.lng) <= r }.sortedBy { Geo.miles(p.lat, p.lng, it.lat, it.lng) }
                .take((a.int("limit") ?: 10).coerceIn(1, 50))
            val text = if (gyms.isEmpty()) "No clubs within ${(r * 1.609).roundToInt()} km." else gyms.joinToString("\n") { g ->
                "- ${g.name} [${g.id}] · ${g.fullAddress} · ~${(engine.times.minutes(p, LatLng(g.lat, g.lng), 0) * 1.1).roundToInt()} min" +
                    (if (g.hours.isNotBlank()) " · ${com.pfmap.app.data.Hours.humanize(g.hours).joinToString("; ")}" else "")
            }
            ToolResult(text, TripJson.encodeToJsonElement(ListSerializer(Club.serializer()), gyms))
        },

        Tool("drive_time", "Drive time",
            "Driving minutes and miles between two points: from the router (OSRM) when 'verify' is true, otherwise a calibrated estimate.",
            obj(null, listOf("from", "to"), "from" to pointSchema, "to" to pointSchema, "verify" to bool("Ask the router (slower, exact)."))) { a ->
            val f = req(a, "from"); val t = req(a, "to")
            var source = "estimate"
            if (a.bool("verify") == true && engine.times.known(f, t) == null) {
                runCatching { engine.router.route(listOf(f, t)).firstOrNull()?.let { engine.times.record(f, t, it.minutes, it.miles, it.poly, 0) } }
                engine.saveRoutes()
            }
            if (engine.times.known(f, t) != null) source = "router"
            val m = engine.times.minutes(f, t, 0)
            val mi = engine.times.miles(f, t)
            ToolResult("${Planner.fmtMin(m.roundToInt())}, ${mi.roundToInt()} mi ($source)", buildJsonObject { put("minutes", m.roundToInt()); put("miles", mi.roundToInt()); put("source", source) })
        },

        Tool("sun_times", "Sun and light",
            "Sunrise, sunset, golden hour (sun between -4° and +6°) and blue hour for a place and date, in local time.",
            obj(null, listOf("lat", "lng", "date"), "lat" to num("Latitude"), "lng" to num("Longitude"), "date" to str("yyyy-MM-dd"), "days" to int("Consecutive days (default 1, max 14)"))) { a ->
            val lat = a.dbl("lat") ?: throw ToolError("lat required"); val lng = a.dbl("lng") ?: throw ToolError("lng required")
            val date = a.str("date") ?: throw ToolError("date required")
            val tz = Zones.at(lat, lng, engine.clubs)
            val days = (0 until (a.int("days") ?: 1).coerceIn(1, 14)).map { Sun.day(Dates.plusDays(date, it), lat, lng, tz) }
            ToolResult(days.joinToString("\n") { "${it.date} ($tz): ${it.describe()}; blue hour ${it.blueMorning} and ${it.blueEvening}" },
                TripJson.encodeToJsonElement(ListSerializer(com.pfmap.app.wander.SunDay.serializer()), days))
        },

        Tool("weather", "Weather and macro conditions",
            "Daily forecast (up to 16 days) with rain over the previous three days and what it means for moss, lichen and fungi photography.",
            obj(null, listOf("lat", "lng"), "lat" to num("Latitude"), "lng" to num("Longitude"), "date" to str("Only this date (yyyy-MM-dd)"))) { a ->
            val p = LatLng(a.dbl("lat") ?: throw ToolError("lat required"), a.dbl("lng") ?: throw ToolError("lng required"))
            val all = runCatching { engine.weather.days(p) }.getOrElse { throw ToolError("Weather unavailable: ${it.message}") }
            val days = a.str("date")?.let { d -> listOfNotNull(all[d]) } ?: all.values.toList()
            ToolResult(days.joinToString("\n") { "${it.date}: ${it.describe()}" }.ifBlank { "No forecast for that date (only 16 days ahead)." },
                TripJson.encodeToJsonElement(ListSerializer(com.pfmap.app.wander.DayWeather.serializer()), days))
        },

        Tool("compose_trip", "Compose a trip from intent",
            "Turns an intent into a day-by-day plan: where to wake up, which walks each morning (in golden hour where it fits), the Planet Fitness shower " +
                "after the walks, work blocks in the lunch and dinner peaks, the drive, and a legal drive-in camp each night. Weighs any recreation block " +
                "against moving on and says which it chose and why. Returns a trip id for export_calendar and get_trip. Every place, camp and club in the " +
                "result comes from the catalogs: present them as given, and change the plan by editing the intent and composing again.",
            obj(null, listOf("intent"), "intent" to intentSchema,
                "verifyDrives" to bool("Check every drive with the router (slower; more exact)."),
                "weather" to bool("Add forecasts for days within 16 days (default true)."))) { a ->
            val intentEl = a["intent"] as? JsonObject ?: throw ToolError("intent is required")
            val intent = runCatching { TripJson.decodeFromJsonElement(Intent.serializer(), intentEl) }.getOrElse { throw ToolError("Bad intent: ${it.message}") }
            runCatching { Dates.toEpochDay(intent.startDate) }.getOrElse { throw ToolError("startDate must be yyyy-MM-dd") }
            val verify = a.bool("verifyDrives") == true
            // With real routes, compose twice: the first pass calibrates drive times for the area choices of the second.
            if (verify) engine.composer(true, false).compose(intent)
            val c = engine.composer(verify, a.bool("weather") != false).compose(intent)
            engine.saveRoutes()
            val id = tripId(intent)
            engine.saveComposition(id, c)
            ToolResult(Render.composition(c, id), buildJsonObject {
                put("tripId", id)
                put("composition", TripJson.encodeToJsonElement(Composition.serializer(), c))
            })
        },

        Tool("get_trip", "Get a composed trip",
            "A trip composed earlier, by id: the readable plan, or one day's full timeline.",
            obj(null, listOf("tripId"), "tripId" to str("From compose_trip"), "day" to int("Only this day number"))) { a ->
            val id = a.str("tripId") ?: throw ToolError("tripId required")
            val c = engine.loadComposition(id) ?: throw ToolError("No trip '$id'.")
            val day = a.int("day")
            if (day != null) {
                val d = c.days.firstOrNull { it.day == day } ?: throw ToolError("No day $day.")
                ToolResult(Render.day(d), TripJson.encodeToJsonElement(com.pfmap.app.wander.WanderDay.serializer(), d))
            } else ToolResult(Render.composition(c, id), TripJson.encodeToJsonElement(Composition.serializer(), c))
        },

        Tool("export_calendar", "Put a trip on a calendar",
            "Writes a composed trip to an iCalendar file for a named calendar (default 'Cloud Wandering'): an all-day summary per day plus timed walks, " +
                "showers, work, drives and camps. Trips accumulate in the calendar (re-exporting a trip replaces it). Returns the .ics path, a subscribable " +
                "feed URL when the server is public (Google Calendar: Other calendars → From URL), and the events as JSON for agents that write to Google " +
                "Calendar themselves.",
            obj(null, listOf("tripId"), "tripId" to str("From compose_trip"), "calendarName" to str("Calendar name (default 'Cloud Wandering')"),
                "replaceAll" to bool("Clear other trips from this calendar first."))) { a ->
            val id = a.str("tripId") ?: throw ToolError("tripId required")
            val c = engine.loadComposition(id) ?: throw ToolError("No trip '$id'.")
            val name = a.str("calendarName")?.ifBlank { null } ?: "Cloud Wandering"
            val st = engine.calendarState(name)
            val ids = (if (a.bool("replaceAll") == true) emptyList() else st.trips.filter { it != id }) + id
            val comps = ids.mapNotNull { engine.loadComposition(it) }
            val ics = Ics.calendar(name, comps.flatMap { it.days }, name)
            val f = engine.saveCalendar(Engine.CalendarState(name, ids), ics)
            val feed = engine.feedUrl(name)
            val text = buildString {
                append("Calendar \"$name\": ${comps.size} trip(s), ${comps.sumOf { it.days.size }} days, ${comps.sumOf { cc -> cc.days.sumOf { it.events.size } }} timed events.\n")
                append("File: ${f.absolutePath}\n")
                if (feed != null) append("Subscribe (Google Calendar → Other calendars → From URL): $feed\nIt refreshes as trips are re-exported.\n")
                else append("Import the file into Google Calendar (Settings → Import & export → choose the '$name' calendar), or run the server with --public-url to get a subscribable feed.\n")
            }
            ToolResult(text, buildJsonObject {
                put("calendar", name); put("file", f.absolutePath); feed?.let { put("feedUrl", it) }
                put("events", buildJsonArray { c.days.forEach { d -> d.events.forEach { e -> add(TripJson.encodeToJsonElement(com.pfmap.app.wander.Event.serializer(), e)) } } })
                put("timeZone", c.days.firstOrNull()?.timeZone ?: "UTC")
            })
        },

        Tool("plan_trip", "Plan a long trip",
            "The original long-trip planner: start, stops with stay days, end, a day count and rules (daily drive limit, minutes from camp to a Planet Fitness). " +
                "Returns each day's camp, club and drive with problems and fixes. Use compose_trip for taste-driven wandering; this for A-to-B-to-C trips.",
            obj(null, listOf("trip"), "trip" to obj("Trip: {startDate, targetDays, stops:[{id,name,lat,lng,stayDays,radiusMin}], legs:[{mode:FILL|FASTEST|FIXED, days}], rules:{maxDriveMin,maxToGymMin,maxNightsPerCamp,padPercent,verifiedOnly,pace}}", listOf("startDate", "stops")),
                "verifyDrives" to bool("Check drives with the router."))) { a ->
            val trip = runCatching { TripJson.decodeFromJsonElement(Trip.serializer(), a["trip"]!!) }.getOrElse { throw ToolError("Bad trip: ${it.message}") }
            val data = engine.tripData()
            val planner = Planner(data, engine.times)
            val plan = if (a.bool("verifyDrives") == true) TripRefiner(planner, engine.times, engine.router).planAndVerify(trip) else planner.plan(trip.copy(legs = trip.legs.ifEmpty { List(trip.stops.size - 1) { com.pfmap.app.trip.Leg() } }))
            engine.saveRoutes()
            val id = "p" + MessageDigest.getInstance("SHA-1").digest(TripJson.encodeToString(Trip.serializer(), trip).toByteArray()).take(5).joinToString("") { "%02x".format(it) }
            val days = com.pfmap.app.wander.PlanCalendar.days(trip, plan, data)
            engine.saveComposition(id, Composition(title = trip.name, summary = "", choice = "", alternatives = emptyList(), days = days,
                problems = plan.problems.map { it.message }, areas = emptyList(), trip = trip, sources = listOf("Camps: USFS, BLM, OpenStreetMap", "Clubs: All the Places, Overture Maps, OpenStreetMap")))
            val text = buildString {
                append("Trip $id (export_calendar with this tripId to put it on a calendar).\n")
                append("${plan.days.size} days, ${plan.totalMiles} mi, ${Planner.fmtMin(plan.totalDriveMin)} driving.\n")
                for (d in plan.days) {
                    val g = data.gymById[d.gymId]; val c = d.campId?.let { data.campById[it] }
                    append("Day ${d.day} ${d.date} · ${d.segLabel} · PF ${g?.name ?: "?"} · ${Planner.fmtMin(d.driveMin)} · ${c?.name ?: "—"}\n")
                }
                plan.problems.forEach { append("! ${if (it.day > 0) "Day ${it.day}: " else ""}${it.message}\n") }
            }
            ToolResult(text, TripJson.encodeToJsonElement(com.pfmap.app.trip.Plan.serializer(), plan))
        },

        Tool("import_camps", "Import your own camp spots",
            "Adds camp spots from a GPX, KML or CSV file (for example your iOverlander, Campendium or Google My Maps export). They stay on this " +
                "server, count as confirmed spots, and compose_trip and plan_trip can use them. Give the file's text, or a path on this server.",
            obj(null, emptyList(), "fileName" to str("Original file name (its extension picks the format)"), "content" to str("The file's text"),
                "path" to str("A file path on the server instead of content"), "replace" to bool("Replace your earlier spots instead of adding"))) { a ->
            val path = a.str("path")
            val text = a.str("content") ?: path?.let { java.io.File(it).takeIf { f -> f.isFile }?.readText() } ?: throw ToolError("Give 'content' or a readable 'path'.")
            val name = a.str("fileName") ?: path?.substringAfterLast('/') ?: "spots.gpx"
            val (added, total) = engine.importCamps(name, text, a.bool("replace") == true)
            if (added == 0) throw ToolError("No camp spots found in $name (GPX waypoints, KML placemarks, or CSV with lat/lng columns).")
            ToolResult("Added $added spots from $name; you now have $total of your own.", buildJsonObject { put("added", added); put("total", total) })
        },

        Tool("refresh_data", "Refresh data",
            "Downloads the newest published club, camp and place lists.",
            obj(null, emptyList())) { _ -> ToolResult(engine.refresh()) },
    )

    private fun ranked1(p: com.pfmap.app.wander.Place, t: Taste) = com.pfmap.app.wander.Scoring.score(p, t)

    private fun nearestGym(p: LatLng): Club? = engine.clubs.minByOrNull { Geo.miles(p.lat, p.lng, it.lat, it.lng) }

    private fun tripId(i: Intent): String {
        val h = MessageDigest.getInstance("SHA-1").digest(TripJson.encodeToString(Intent.serializer(), i).toByteArray())
        return "t" + h.take(5).joinToString("") { "%02x".format(it) }
    }

    fun byName(name: String): Tool? = all.firstOrNull { it.name == name }

    fun call(name: String, args: JsonObject): ToolResult {
        val t = byName(name) ?: return ToolResult("Unknown tool '$name'.", isError = true)
        return try {
            t.run(args)
        } catch (e: ToolError) {
            ToolResult(e.message ?: "Error", isError = true)
        } catch (e: Exception) {
            System.err.println("Tool $name failed: $e")
            ToolResult("${e::class.simpleName}: ${e.message}", isError = true)
        }
    }
}
