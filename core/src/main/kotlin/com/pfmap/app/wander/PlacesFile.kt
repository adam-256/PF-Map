package com.pfmap.app.wander

import com.pfmap.app.trip.Geo
import com.pfmap.app.trip.LatLng
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.cos
import kotlin.math.floor

/** The published catalog of places (data/places.json.gz), built weekly from OpenStreetMap + Wikidata. */
@Serializable
data class PlacesFile(
    val version: String,
    val generated: String,
    val source: String = "",
    val count: Int = 0,
    val places: List<Place> = emptyList(),
)

/** Compact on disk: default fields are left out. */
val PlacesJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    coerceInputValues = true
}

object PlacesIO {
    fun read(input: InputStream): PlacesFile {
        val stream = input.buffered().let { b ->
            b.mark(2)
            val gz = b.read() == 0x1f && b.read() == 0x8b
            b.reset()
            if (gz) GZIPInputStream(b) else b
        }
        return stream.use { PlacesJson.decodeFromString(PlacesFile.serializer(), it.readBytes().toString(Charsets.UTF_8)) }
    }

    fun read(file: File): PlacesFile = read(file.inputStream())

    fun write(file: File, pf: PlacesFile) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        GZIPOutputStream(tmp.outputStream().buffered()).use { it.write(PlacesJson.encodeToString(PlacesFile.serializer(), pf).toByteArray()) }
        tmp.renameTo(file)
    }

    /**
     * Streams features from `osmium export -f geojsonseq -a type,id`: one feature per line (optionally
     * prefixed with the RS character). Ways and relations are reduced to the centre of their bounding box.
     */
    fun readGeojsonseq(input: InputStream, sink: (RawFeature) -> Unit) {
        input.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim().trimStart('\u001e')
                if (line.isEmpty()) continue
                val f = runCatching { PlacesJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                val props = (f["properties"] as? JsonObject) ?: continue
                val type = props["@type"]?.jsonPrimitive?.contentOrNull ?: "node"
                val id = props["@id"]?.jsonPrimitive?.contentOrNull ?: continue
                val c = centre(f["geometry"] as? JsonObject ?: continue) ?: continue
                val tags = HashMap<String, String>()
                for ((k, v) in props) if (!k.startsWith("@") && v is JsonPrimitive) tags[k] = v.contentOrNull.orEmpty()
                sink(RawFeature("osm:${type.first()}$id", c.lat, c.lng, tags))
            }
        }
    }

    /** Bounding-box centre of any GeoJSON geometry (a point for points). */
    fun centre(geometry: JsonObject): LatLng? {
        var minLat = 90.0; var maxLat = -90.0; var minLng = 180.0; var maxLng = -180.0
        var any = false
        fun walk(e: kotlinx.serialization.json.JsonElement) {
            if (e !is JsonArray) return
            val a = e.jsonArray
            if (a.size >= 2 && a[0] is JsonPrimitive) {
                val lng = (a[0] as JsonPrimitive).doubleOrNull ?: return
                val lat = (a[1] as JsonPrimitive).doubleOrNull ?: return
                any = true
                if (lat < minLat) minLat = lat; if (lat > maxLat) maxLat = lat
                if (lng < minLng) minLng = lng; if (lng > maxLng) maxLng = lng
            } else a.forEach { walk(it) }
        }
        geometry["coordinates"]?.let { walk(it) }
        (geometry["geometries"] as? JsonArray)?.forEach { g -> (g as? JsonObject)?.get("coordinates")?.let { walk(it) } }
        return if (any) LatLng((minLat + maxLat) / 2, (minLng + maxLng) / 2) else null
    }
}

/** The published catalog in memory, with a grid index for corridor and radius queries. */
class IndexedCatalog(val places: List<Place>, override val about: String = "OpenStreetMap + Wikidata catalog") : PlaceCatalog {
    private val cell = 0.1
    private val grid = HashMap<Long, MutableList<Int>>()

    init {
        places.forEachIndexed { i, p -> grid.getOrPut(key(cy(p.lat), cx(p.lng))) { ArrayList() }.add(i) }
    }

    private fun cy(lat: Double) = floor(lat / cell).toLong()
    private fun cx(lng: Double) = floor(lng / cell).toLong()
    private fun key(y: Long, x: Long) = (y shl 32) xor (x and 0xffffffffL)

    /** Whether the catalog has any place within [radiusKm] of [p] (does it cover this region at all?). */
    fun covers(p: LatLng, radiusKm: Double = 60.0): Boolean = around(p, radiusKm).isNotEmpty()

    fun around(p: LatLng, radiusKm: Double): List<Int> {
        val out = ArrayList<Int>()
        val dLat = radiusKm / 111.0
        val dLng = radiusKm / (111.0 * cos(Math.toRadians(p.lat)).coerceAtLeast(0.2))
        for (y in cy(p.lat - dLat)..cy(p.lat + dLat)) for (x in cx(p.lng - dLng)..cx(p.lng + dLng)) {
            val b = grid[key(y, x)] ?: continue
            for (i in b) if (Geo.miles(p, places[i].pos) * 1.609 <= radiusKm) out.add(i)
        }
        return out
    }

    override fun along(path: List<LatLng>, radiusKm: Double): List<Place> {
        val seen = HashSet<Int>()
        val pts = densify(path, radiusKm * 0.5)
        for (p in pts) seen.addAll(around(p, radiusKm))
        return seen.sorted().map { places[it] }
    }

    override fun named(name: String, near: LatLng?, radiusKm: Double): List<Place> {
        val q = PlaceBuilder.norm(name)
        if (q.isEmpty()) return emptyList()
        val pool = if (near != null) around(near, radiusKm).map { places[it] } else places
        val hits = pool.filter { PlaceBuilder.norm(it.name).contains(q) }
        return if (near != null) hits.sortedBy { Geo.miles(near, it.pos) } else hits.sortedByDescending { it.fame }
    }

    /** Points along [path] no more than [stepKm] apart, so circles of radius >= 2*step cover the corridor. */
    private fun densify(path: List<LatLng>, stepKm: Double): List<LatLng> {
        if (path.size < 2) return path
        val out = ArrayList<LatLng>()
        for (i in 0 until path.size - 1) {
            val a = path[i]; val b = path[i + 1]
            val km = Geo.miles(a, b) * 1.609
            val n = (km / stepKm.coerceAtLeast(1.0)).toInt().coerceAtLeast(1)
            for (k in 0 until n) out.add(LatLng(a.lat + (b.lat - a.lat) * k / n, a.lng + (b.lng - a.lng) * k / n))
        }
        out.add(path.last())
        return out
    }
}

/** The catalog first; live OpenStreetMap only where the catalog has nothing nearby. */
class LayeredCatalog(private val primary: IndexedCatalog?, private val live: PlaceCatalog?) : PlaceCatalog {
    override val about: String
        get() = listOfNotNull(primary?.let { "${it.about} (${it.places.size} places)" }, live?.about).joinToString("; then ")

    override fun along(path: List<LatLng>, radiusKm: Double): List<Place> {
        val base = primary?.along(path, radiusKm).orEmpty()
        val uncovered = primary == null || path.any { !primary.covers(it) }
        val l = live
        if (!uncovered || l == null) return base
        val extra = runCatching { l.along(path, radiusKm) }.getOrDefault(emptyList())
        return PlaceBuilder.dedupe(base + extra)
    }

    override fun named(name: String, near: LatLng?, radiusKm: Double): List<Place> {
        val hits = primary?.named(name, near, radiusKm).orEmpty()
        val l = live
        if (hits.isNotEmpty() || l == null) return hits
        return runCatching { l.named(name, near, radiusKm) }.getOrDefault(emptyList())
    }
}

internal fun String.lc() = lowercase(Locale.US)
