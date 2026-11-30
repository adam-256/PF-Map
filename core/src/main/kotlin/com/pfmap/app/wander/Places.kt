package com.pfmap.app.wander

import com.pfmap.app.data.Http
import com.pfmap.app.trip.Geo
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.TripJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A place worth stopping for, certified by OpenStreetMap (and Wikidata where it has an entry). */
@Serializable
data class Place(
    /** "osm:n123", "osm:w456", "osm:r789". */
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val kind: String,
    /** Subject key -> how strongly the place belongs to it, 0..1. */
    val subjects: Map<String, Double>,
    /** Wikipedia language editions with an article: a rough measure of fame. */
    val fame: Int = 0,
    /** Mapper/manager signals that it's worth a visit, 0..1. */
    val quality: Double = 0.0,
    val wikidata: String = "",
    val wikipedia: String = "",
    val description: String = "",
    val image: String = "",
    val website: String = "",
    val fee: Boolean = false,
) {
    val pos: LatLng get() = LatLng(lat, lng)
    val mapUrl: String get() = "https://www.openstreetmap.org/" + when (id.getOrNull(4)) { 'w' -> "way"; 'r' -> "relation"; else -> "node" } + "/" + id.drop(5)
    val dwellMin: Int get() = subjects.maxByOrNull { it.value }?.key?.let { Subjects.BY_KEY[it]?.dwellMin } ?: 45
    val walk: String get() = subjects.maxByOrNull { it.value }?.key?.let { Subjects.BY_KEY[it]?.walk } ?: "short"
}

/**
 * Taste as weights. Agents build it from conversation: "the rockiest places" -> rocks 1.0, summit 0.8,
 * quarry 0.8; "fungi, lichen and moss for macro" -> moss 1.0; "I don't like hiking for exercise" ->
 * lowEffort. Weights run -1 (avoid) .. 1 (love); missing subjects count 0.
 */
@Serializable
data class Taste(
    val likes: Map<String, Double> = mapOf("rocks" to 0.6, "waterfall" to 0.6, "gorge" to 0.6, "vista" to 0.5, "moss" to 0.4, "fields" to 0.3),
    /** 0 = famous sights only, 1 = hidden gems only. */
    val gems: Double = 0.5,
    /** Prefer places where the payoff is along the way, not hikes for the sake of exercise. */
    val lowEffort: Boolean = true,
    /** Words in a name that delight ("rocks", "hemlock", "ledges"). */
    val keywords: List<String> = emptyList(),
    val avoidKeywords: List<String> = emptyList(),
)

@Serializable
data class ScoredPlace(
    val place: Place,
    val score: Double,
    /** Widely known: several Wikipedia editions. */
    val mustSee: Boolean,
    /** Good signs, little fame. */
    val hiddenGem: Boolean,
    val why: String,
)

object Scoring {
    fun fameNorm(fame: Int): Double = (ln(1.0 + fame) / ln(61.0)).coerceIn(0.0, 1.0)

    /**
     * score = match × (0.5 + 0.5 × appeal)
     *   match  – how well the place's subjects fit the taste: the best weighted subject, plus a little
     *            credit (30%, capped) for the others, so a mossy gorge with a waterfall beats a bare one.
     *   appeal – fame for someone who wants the classics, quiet quality for someone who wants hidden
     *            gems, blended by taste.gems.
     */
    fun score(p: Place, t: Taste): ScoredPlace {
        var best = 0.0
        var bestKey = ""
        var rest = 0.0
        var penalty = 1.0
        for ((k, c) in p.subjects) {
            val w = t.likes[k] ?: 0.0
            if (w < 0 && c >= 0.5) penalty *= (1 + w * c).coerceAtLeast(0.0)
            val v = w * c
            if (v > best) { rest += best; best = v; bestKey = k } else if (v > 0) rest += v
        }
        var match = best + 0.3 * min(rest, 1.0)
        val lname = p.name.lowercase(Locale.US)
        if (t.keywords.any { it.isNotBlank() && lname.contains(it.lowercase(Locale.US)) }) match += 0.25
        if (t.avoidKeywords.any { it.isNotBlank() && lname.contains(it.lowercase(Locale.US)) }) penalty *= 0.2
        val fn = fameNorm(p.fame)
        val g = t.gems.coerceIn(0.0, 1.0)
        val appeal = (1 - g) * fn + g * p.quality * (1 - 0.6 * fn)
        var s = match * (0.5 + 0.5 * appeal) * penalty
        if (t.lowEffort && p.walk == "long" && (t.likes["summit"] ?: 0.0) < 0.6) s *= 0.75
        val mustSee = p.fame >= 3
        val gem = p.fame <= 1 && p.quality >= 0.45 && match >= 0.5
        val why = buildList {
            add(p.kind)
            Subjects.BY_KEY[bestKey]?.let { add(it.label.lowercase()) }
            if (mustSee) add("well known (${p.fame} Wikipedia editions)")
            if (gem) add("hidden gem")
            if (p.fee) add("fee")
        }.joinToString(" · ")
        return ScoredPlace(p, Math.round(s * 1000) / 1000.0, mustSee, gem, why)
    }
}

/** Minimal persistent cache for slow lookups; a directory of files keyed by a hash. */
class FileCache(private val dir: File) {
    private fun file(key: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, h)
    }

    fun get(key: String, maxAgeMs: Long): String? {
        val f = file(key)
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > maxAgeMs) return null
        return runCatching { f.readText() }.getOrNull()
    }

    fun put(key: String, value: String) {
        runCatching {
            dir.mkdirs()
            val f = file(key)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(value)
            tmp.renameTo(f)
        }
    }
}

/** One mapped feature as Overpass returns it. */
data class RawFeature(val id: String, val lat: Double, val lng: Double, val tags: Map<String, String>)

/** Where places come from; the composer only ever routes to what a source returned. */
interface PlaceSource {
    /** Features within [radiusKm] of a path (one point = a circle). */
    fun along(path: List<LatLng>, radiusKm: Double): List<RawFeature>

    /** Features whose name matches [name] within [radiusKm] of [near]. */
    fun named(name: String, near: LatLng, radiusKm: Double): List<RawFeature>
}

/**
 * OpenStreetMap through the Overpass API. Tries each mirror in turn; caches answers for two weeks
 * (natural features don't move).
 */
class OverpassSource(
    private val cache: FileCache?,
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val timeoutMs: Int = 150_000,
) : PlaceSource {

    override fun along(path: List<LatLng>, radiusKm: Double): List<RawFeature> {
        val out = LinkedHashMap<String, RawFeature>()
        for (chunk in chunks(path)) for (f in run(corridorQuery(chunk, (radiusKm * 1000).toInt()))) out[f.id] = f
        return out.values.toList()
    }

    override fun named(name: String, near: LatLng, radiusKm: Double): List<RawFeature> {
        val pattern = name.trim().replace(Regex("[^\\p{L}\\p{N} ]"), ".").replace(Regex("\\s+"), ".*")
        if (pattern.isBlank()) return emptyList()
        val around = "around:${(radiusKm * 1000).toInt()},${fmt(near.lat)},${fmt(near.lng)}"
        return run("[out:json][timeout:90];nwr[\"name\"~\"$pattern\",i]($around);out center tags qt;")
    }

    private fun chunks(path: List<LatLng>): List<List<LatLng>> {
        if (path.size <= 1) return listOf(path)
        val thin = Geo.thin(path, 6.0)
        val out = ArrayList<List<LatLng>>()
        var cur = ArrayList<LatLng>()
        var miles = 0.0
        for (p in thin) {
            if (cur.isNotEmpty()) miles += Geo.miles(cur.last(), p)
            cur.add(p)
            if (miles >= 90 || cur.size >= 20) { out.add(cur); cur = arrayListOf(p); miles = 0.0 }
        }
        if (cur.size > 1 || out.isEmpty()) out.add(cur)
        return out
    }

    fun run(query: String): List<RawFeature> {
        cache?.get(query, CACHE_MS)?.let { return parse(it) }
        var last: Exception? = null
        for (ep in endpoints) {
            try {
                val body = Http.post(ep, "data=" + URLEncoder.encode(query, "UTF-8"),
                    mapOf("Content-Type" to "application/x-www-form-urlencoded"), timeoutMs)
                val parsed = parse(body)
                cache?.put(query, body)
                return parsed
            } catch (e: Exception) {
                last = e
            }
        }
        throw PlaceLookupException("OpenStreetMap (Overpass) is unreachable right now: ${last?.message}", last)
    }

    companion object {
        val DEFAULT_ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )
        private const val CACHE_MS = 14L * 86_400_000L

        private fun fmt(v: Double) = "%.5f".format(Locale.US, v)

        private val FILTERS = listOf(
            """nwr["waterway"="waterfall"]["name"]""",
            """nwr["natural"~"^(waterfall|cliff|bare_rock|rock|stone|arch|rock_shelter|cave_entrance|gorge|blockfield|boulder)$"]["name"]""",
            """nwr["natural"="valley"]["name"~"gorge|glen|ravine|canyon|gulf|chasm|gulch|notch|flume|narrows",i]""",
            """node["natural"="peak"]["name"]["wikidata"]""",
            """node["natural"="peak"]["name"~"rock|ledge|knob|bald|pinnacle|crag|lookout|cliff|dome",i]""",
            """nwr["tourism"="viewpoint"]["name"]""",
            """nwr["tourism"="attraction"]["name"]""",
            """nwr["leisure"~"^(nature_reserve|park)$"]["name"~"rock|glen|gorge|falls|canyon|ravine|natural area|wild area|bog|hemlock|old.?growth|quarr|meadow|barrens|preserve|ledge|cave|boulder",i]""",
            """nwr["boundary"="protected_area"]["name"~"natural area|wild area|preserve|bog|rocks|glen|gorge|ravine|barrens|hemlock|old.?growth|quarr",i]""",
            """nwr["natural"~"^(grassland|heath|wetland)$"]["name"]""",
            """nwr["landuse"="meadow"]["name"]""",
            """nwr["historic"="quarry"]""",
            """nwr["landuse"="quarry"]["name"~"preserve|park|historic|old|abandoned",i]""",
            """nwr["old_growth"="yes"]""",
            """nwr["geological"]["name"]""",
            """way["bridge"]["covered"="yes"]["name"]""",
            """nwr["historic"~"^(ruins|furnace|charcoal_pile|lime_kiln)$"]["name"]""",
        )

        fun corridorQuery(path: List<LatLng>, radiusM: Int): String {
            val around = "around:$radiusM," + path.joinToString(",") { "${fmt(it.lat)},${fmt(it.lng)}" }
            return "[out:json][timeout:120];(" + FILTERS.joinToString("") { "$it($around);" } + ");out center tags qt;"
        }

        fun parse(json: String): List<RawFeature> {
            val root = TripJson.parseToJsonElement(json).jsonObject
            val els = root["elements"]?.jsonArray ?: return emptyList()
            return els.mapNotNull { e ->
                val o = e.jsonObject
                val type = o["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val c = (o["center"] as? JsonObject) ?: o
                val lat = c["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val lng = c["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                val tags = (o["tags"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
                RawFeature("osm:${type.first()}$id", lat, lng, tags)
            }
        }
    }
}

class PlaceLookupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Fame, a one-line description and a picture for items that have a Wikidata entry. Fame counts
 * Wikipedia editions with an article, leaving out the bot-built Cebuano, Swedish and Waray editions
 * that hold a stub for nearly every mapped US hill and swamp.
 */
class WikidataEnricher(private val cache: FileCache?, private val log: (String) -> Unit = {}) {
    data class Info(val sitelinks: Int, val description: String, val image: String)

    fun lookup(ids: Collection<String>): Map<String, Info> {
        val out = HashMap<String, Info>()
        val todo = ArrayList<String>()
        for (id in ids.filter { Regex("Q\\d+").matches(it) }.distinct()) {
            val hit = cache?.get("wd2:$id", CACHE_MS)
            if (hit != null) {
                val p = hit.split('\u0001')
                out[id] = Info(p.getOrNull(0)?.toIntOrNull() ?: 0, p.getOrNull(1).orEmpty(), p.getOrNull(2).orEmpty())
            } else todo.add(id)
        }
        val batches = todo.chunked(100)
        batches.forEachIndexed { bi, batch ->
            if (bi % 20 == 0 && batches.size > 1) log("Wikidata batch ${bi + 1}/${batches.size}")
            val q = "SELECT ?item (COUNT(DISTINCT ?site) AS ?links) (SAMPLE(?d) AS ?desc) (SAMPLE(?i) AS ?img) WHERE { " +
                "VALUES ?item { ${batch.joinToString(" ") { "wd:$it" }} } " +
                "OPTIONAL { ?article schema:about ?item ; schema:isPartOf ?site . " +
                "FILTER(CONTAINS(STR(?site), \"wikipedia.org\") && !REGEX(STR(?site), \"//(ceb|sv|war)\\\\.\")) } " +
                "OPTIONAL { ?item schema:description ?d . FILTER(LANG(?d) = \"en\") } " +
                "OPTIONAL { ?item wdt:P18 ?i } } GROUP BY ?item"
            var body: String? = null
            for (attempt in 0 until 3) {
                body = runCatching {
                    Http.post("https://query.wikidata.org/sparql", "format=json&query=" + URLEncoder.encode(q, "UTF-8"),
                        mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/sparql-results+json"), 60_000)
                }.getOrNull()
                if (body != null) break
                Thread.sleep(2_000L * (attempt + 1))
            }
            val rows = runCatching {
                TripJson.parseToJsonElement(body ?: return@forEachIndexed).jsonObject["results"]!!.jsonObject["bindings"]!!.jsonArray
            }.getOrNull() ?: return@forEachIndexed
            for (r in rows) {
                val o = r.jsonObject
                fun v(k: String) = o[k]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
                val id = v("item").substringAfterLast('/')
                out[id] = Info(v("links").toIntOrNull() ?: 0, v("desc"), v("img").replace("http://", "https://"))
            }
            for (id in batch) {
                val i = out[id] ?: Info(0, "", "").also { out[id] = it }
                cache?.put("wd2:$id", "${i.sitelinks}\u0001${i.description}\u0001${i.image}")
            }
        }
        return out
    }

    private companion object { const val CACHE_MS = 30L * 86_400_000L }
}

/** Where ranked places come from. The composer only ever routes to places a catalog returned. */
interface PlaceCatalog {
    /** Places within [radiusKm] of a path (one point = a circle). */
    fun along(path: List<LatLng>, radiusKm: Double): List<Place>

    /** Places whose name contains [name], nearest to [near] first. */
    fun named(name: String, near: LatLng?, radiusKm: Double): List<Place>

    /** One line for the agent: what this catalog is built from. */
    val about: String
}

/** Classifies, merges and enriches raw mapped features into places. */
object PlaceBuilder {
    fun fromFeature(f: RawFeature, keepUnclassified: Boolean = false): Place? {
        val subjects = Subjects.classify(f.tags)
        if (!keepUnclassified && (subjects.values.maxOrNull() ?: 0.0) < 0.5) return null
        val name = f.tags["name"].orEmpty().trim().ifBlank { return null }
        return Place(
            id = f.id, name = name, lat = round5(f.lat), lng = round5(f.lng),
            kind = Subjects.kind(f.tags, subjects), subjects = subjects.mapValues { Math.round(it.value * 100) / 100.0 },
            quality = Math.round(Subjects.quality(f.tags) * 100) / 100.0,
            wikidata = f.tags["wikidata"].orEmpty().substringBefore(';'), wikipedia = f.tags["wikipedia"].orEmpty(),
            description = f.tags["description"].orEmpty().take(240),
            website = (f.tags["website"] ?: f.tags["contact:website"] ?: f.tags["url"]).orEmpty(),
            fee = f.tags["fee"] == "yes",
        )
    }

    fun enrich(places: List<Place>, wikidata: WikidataEnricher?): List<Place> {
        val info = wikidata?.let { w -> runCatching { w.lookup(places.map { it.wikidata }.filter { it.isNotBlank() }) }.getOrNull() }.orEmpty()
        return places.map { p ->
            val i = info[p.wikidata] ?: return@map p
            p.copy(fame = i.sitelinks, description = p.description.ifBlank { i.description.take(240) }, image = i.image)
        }
    }

    /** One entry per real place: a node and its park polygon, or a waterfall mapped twice, become one. */
    fun dedupe(ps: List<Place>): List<Place> {
        val sorted = ps.sortedWith(compareByDescending<Place> { it.wikidata.isNotBlank() }.thenByDescending { it.quality })
        val out = ArrayList<Place>(sorted.size)
        val grid = HashMap<Long, MutableList<Int>>()
        fun cell(lat: Double, lng: Double) = (Math.floor(lat / 0.05).toLong() shl 32) xor (Math.floor(lng / 0.05).toLong() and 0xffffffffL)
        outer@ for (p in sorted) {
            val key = norm(p.name)
            val cy = Math.floor(p.lat / 0.05).toLong()
            val cx = Math.floor(p.lng / 0.05).toLong()
            val wide = p.kind in AREA_KINDS
            val reach = if (wide) 4L else 2L
            for (dy in -reach..reach) for (dx in -reach..reach) {
                val bucket = grid[((cy + dy) shl 32) xor ((cx + dx) and 0xffffffffL)] ?: continue
                for (i in bucket) {
                    val q = out[i]
                    val sameName = norm(q.name) == key
                    val sameEntity = p.wikidata.isNotBlank() && p.wikidata == q.wikidata
                    // Big parks are often mapped twice (boundary + point) a few miles apart.
                    val limit = if (wide || q.kind in AREA_KINDS) 12.0 else 4.0
                    if ((sameName || sameEntity) && Geo.miles(p.pos, q.pos) < limit) {
                        val subjects = HashMap(q.subjects)
                        for ((k, v) in p.subjects) subjects[k] = max(v, subjects[k] ?: 0.0)
                        out[i] = q.copy(subjects = subjects, quality = max(q.quality, p.quality), fame = max(q.fame, p.fame),
                            wikidata = q.wikidata.ifBlank { p.wikidata }, wikipedia = q.wikipedia.ifBlank { p.wikipedia },
                            description = q.description.ifBlank { p.description }, website = q.website.ifBlank { p.website })
                        continue@outer
                    }
                }
            }
            grid.getOrPut(cell(p.lat, p.lng)) { ArrayList() }.add(out.size)
            out.add(p)
        }
        return out
    }

    fun norm(s: String) = s.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
    private val AREA_KINDS = setOf("preserve", "park", "state park", "natural area")
    private fun round5(v: Double) = Math.round(v * 1e5) / 1e5
}

/** Live places from a [PlaceSource] (Overpass), for regions the published catalog doesn't cover. */
class LiveCatalog(private val source: PlaceSource, private val wikidata: WikidataEnricher?) : PlaceCatalog {
    override val about = "OpenStreetMap (live Overpass query) with Wikidata fame"

    override fun along(path: List<LatLng>, radiusKm: Double): List<Place> =
        PlaceBuilder.enrich(PlaceBuilder.dedupe(source.along(path, radiusKm).mapNotNull { PlaceBuilder.fromFeature(it) }), wikidata)

    override fun named(name: String, near: LatLng?, radiusKm: Double): List<Place> {
        val center = near ?: return emptyList()
        val raw = source.named(name, center, radiusKm).mapNotNull { PlaceBuilder.fromFeature(it, keepUnclassified = true) }
        return PlaceBuilder.enrich(PlaceBuilder.dedupe(raw), wikidata).sortedBy { Geo.miles(center, it.pos) }
    }
}

object Ranking {
    fun rank(places: List<Place>, taste: Taste): List<ScoredPlace> =
        places.map { Scoring.score(it, taste) }.filter { it.score > 0.0 }.sortedByDescending { it.score }
}
