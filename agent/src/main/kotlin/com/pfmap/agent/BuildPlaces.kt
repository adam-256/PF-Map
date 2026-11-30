package com.pfmap.agent

import com.pfmap.app.trip.Dates
import com.pfmap.app.wander.FileCache
import com.pfmap.app.wander.Place
import com.pfmap.app.wander.PlaceBuilder
import com.pfmap.app.wander.PlacesFile
import com.pfmap.app.wander.PlacesIO
import com.pfmap.app.wander.WikidataEnricher
import java.io.File

/**
 * `build-places`: turns OpenStreetMap extracts (osmium geojsonseq) into the published places catalog.
 * Classification is the same code the agent and the app use at run time, so there is one definition
 * of "a rock formation" or "a gorge".
 */
object BuildPlaces {
    fun run(args: List<String>) {
        var out = File("data/places.json.gz")
        val inputs = ArrayList<File>()
        var wikidata = true
        var cacheDir: File? = null
        var minCount = 0
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--out" -> out = File(args[++i])
                "--no-wikidata" -> wikidata = false
                "--cache" -> cacheDir = File(args[++i])
                "--min-count" -> minCount = args[++i].toInt()
                else -> inputs += File(a)
            }
            i++
        }
        require(inputs.isNotEmpty()) { "usage: build-places [--out data/places.json.gz] [--no-wikidata] [--cache dir] [--min-count N] file.geojsonseq..." }
        val places = ArrayList<Place>()
        var raw = 0
        for (f in inputs) {
            var n = 0
            PlacesIO.readGeojsonseq(f.inputStream()) { feature ->
                raw++
                PlaceBuilder.fromFeature(feature)?.let { places += it; n++ }
            }
            System.err.println("${f.name}: $n places")
        }
        System.err.println("$raw features -> ${places.size} classified")
        var merged = PlaceBuilder.dedupe(places)
        System.err.println("${merged.size} after merging duplicates")
        if (wikidata) {
            val ids = merged.count { it.wikidata.isNotBlank() }
            System.err.println("Looking up $ids Wikidata entries")
            merged = PlaceBuilder.enrich(merged, WikidataEnricher(cacheDir?.let { FileCache(it) }) { System.err.println(it) })
        }
        merged = merged.sortedWith(compareBy({ it.lat }, { it.lng }))
        if (merged.size < minCount) {
            System.err.println("Only ${merged.size} places (< $minCount); keeping the previous catalog.")
            kotlin.system.exitProcess(3)
        }
        val now = System.currentTimeMillis()
        val pf = PlacesFile(
            version = Dates.fromEpochMillis(now).replace("-", "") + "-" + merged.size,
            generated = Dates.fromEpochMillis(now),
            source = "OpenStreetMap contributors (ODbL) via Geofabrik; fame and descriptions from Wikidata (CC0)",
            count = merged.size,
            places = merged,
        )
        PlacesIO.write(out, pf)
        val bySubject = merged.flatMap { p -> p.subjects.filterValues { it >= 0.5 }.keys }.groupingBy { it }.eachCount()
        System.err.println("Wrote ${out.path}: ${merged.size} places, ${out.length() / 1024} KiB; $bySubject")
    }
}
