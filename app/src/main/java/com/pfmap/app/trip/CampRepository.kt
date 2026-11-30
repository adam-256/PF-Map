package com.pfmap.app.trip

import android.content.Context
import com.pfmap.app.BuildConfig
import com.pfmap.app.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * Camp list storage + update check, mirroring the club list: the APK bundles a snapshot
 * (data/camps.json), and on launch the app polls the tiny camps-meta.json published by the
 * "Update camp list" GitHub Action, downloading the full list only when its hash changed.
 */
class CampRepository(private val context: Context) {
    private val cacheFile = File(context.filesDir, "camps.json")
    private val repo = BuildConfig.DATA_REPO

    private val sources = if (BuildConfig.DATA_BRANCH.isNotEmpty()) {
        listOf(
            "https://raw.githubusercontent.com/$repo/${BuildConfig.DATA_BRANCH}/data/camps-meta.json" to
                "https://raw.githubusercontent.com/$repo/${BuildConfig.DATA_BRANCH}/data/camps.json",
        )
    } else listOf(
        "https://github.com/$repo/releases/download/camps-data/camps-meta.json" to
            "https://github.com/$repo/releases/download/camps-data/camps.json",
        "https://raw.githubusercontent.com/$repo/HEAD/data/camps-meta.json" to
            "https://raw.githubusercontent.com/$repo/HEAD/data/camps.json",
    )

    suspend fun loadLocal(): CampsFile? = withContext(Dispatchers.IO) {
        val bundled = runCatching {
            context.assets.open("camps.json").use { TripJson.decodeFromString(CampsFile.serializer(), it.reader().readText()) }
        }.getOrNull()
        val cached = runCatching { TripJson.decodeFromString(CampsFile.serializer(), cacheFile.readText()) }.getOrNull()
        listOfNotNull(bundled, cached).filter { it.camps.isNotEmpty() }.maxByOrNull { it.generated } ?: bundled ?: cached
    }

    /** Router results for the default trip, verified in CI (data/default-trip.json), to seed a fresh install. */
    fun bundledRoutes(): Map<String, RouteEntry> = runCatching {
        val text = context.assets.open("default-trip.json").use { it.reader().readText() }
        val routes = TripJson.parseToJsonElement(text).jsonObject["routes"] ?: return emptyMap()
        TripJson.decodeFromJsonElement(MapSerializer(String.serializer(), RouteEntry.serializer()), routes)
    }.getOrDefault(emptyMap())

    /** The default trip's plan as verified in CI, if it was made for exactly [trip]. */
    fun bundledPlan(trip: Trip): Plan? = runCatching {
        val text = context.assets.open("default-trip.json").use { it.reader().readText() }
        val plan = TripJson.decodeFromJsonElement(Plan.serializer(), TripJson.parseToJsonElement(text).jsonObject["plan"]!!)
        plan.takeIf { it.tripHash == Planner.tripHash(trip) && it.days.isNotEmpty() }
    }.getOrNull()

    /** A newer list, or null when up to date / offline. */
    suspend fun checkForUpdate(current: CampsFile?): CampsFile? = withContext(Dispatchers.IO) {
        for ((metaUrl, dataUrl) in sources) {
            try {
                val meta = TripJson.decodeFromString(CampsMeta.serializer(), Http.get(metaUrl))
                if (current != null && meta.version == current.version && current.camps.isNotEmpty()) return@withContext null
                val text = Http.get(dataUrl, timeoutMs = 30_000)
                val file = TripJson.decodeFromString(CampsFile.serializer(), text)
                if (file.camps.size < (current?.camps?.size ?: 0) * 7 / 10) error("suspiciously small list")
                val tmp = File(context.filesDir, "camps.json.tmp")
                tmp.writeText(text)
                tmp.renameTo(cacheFile)
                return@withContext file
            } catch (_: Exception) {
                // try the next source
            }
        }
        null
    }
}
