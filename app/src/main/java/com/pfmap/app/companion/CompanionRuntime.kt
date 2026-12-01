package com.pfmap.app.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pfmap.app.MainActivity
import com.pfmap.app.R
import com.pfmap.app.data.ClubRepository
import com.pfmap.app.data.Settings
import com.pfmap.app.trip.CampRepository
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.RouteCache
import com.pfmap.app.trip.TripStore

import com.pfmap.app.wander.IndexedCatalog
import com.pfmap.app.wander.PlaceBuilder
import com.pfmap.app.wander.PlanCalendar
import com.pfmap.app.wander.PlacesIO
import com.pfmap.app.wander.WanderDay
import com.pfmap.app.wander.Zones
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** What the companion screen and its background work share: data, workspace, preferences. */
object CompanionRuntime {
    /** One companion turn at a time across the screen and background work. */
    val lock = Any()
    @Volatile private var host: AppToolHost? = null

    fun workspace(ctx: Context) = com.pfmap.app.companion.Workspace(File(ctx.filesDir, "companion"))

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("companion", Context.MODE_PRIVATE)
    fun selectedModel(ctx: Context): ModelOption? = ModelCatalog.byId(prefs(ctx).getString("model", null))
    fun setSelectedModel(ctx: Context, o: ModelOption?) = prefs(ctx).edit().putString("model", o?.id).apply()
    fun hfToken(ctx: Context): String? = prefs(ctx).getString("hf_token", null)
    fun setHfToken(ctx: Context, t: String?) = prefs(ctx).edit().putString("hf_token", t).apply()
    fun checkInsOn(ctx: Context) = prefs(ctx).getBoolean("checkins", true)
    fun setCheckIns(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("checkins", on).apply(); schedule(ctx) }

    /** The trip data, places catalog and drive times (loaded once; a few seconds the first time). */
    suspend fun host(ctx: Context): AppToolHost = host ?: withContext(Dispatchers.IO) {
        synchronized(this@CompanionRuntime) {
            host ?: run {
                val app = ctx.applicationContext
                val camps = kotlinx.coroutines.runBlocking { CampRepository(app).loadLocal() }?.camps.orEmpty()
                val clubs = Settings.withCustom(kotlinx.coroutines.runBlocking { ClubRepository(app).loadLocal() }?.clubs.orEmpty(), Settings(app).customClubs)
                val store = TripStore(app.filesDir)
                val times = DriveTimes(RouteCache(store.loadRoutes().ifEmpty { CampRepository(app).bundledRoutes() }))
                times.recalibrate()
                val places = runCatching {
                    app.assets.open("places.json.gz").use { PlacesIO.read(it) }.let { IndexedCatalog(PlaceBuilder.dedupe(it.places), "OpenStreetMap + Wikidata catalog ${it.version}") }
                }.getOrNull()
                AppToolHost(app, clubs, camps, times, places).also { host = it }
            }
        }
    }

    /** The days of the active trip: the companion's latest composed trip if it's current, else the trip planner's. */
    fun tripDays(ctx: Context, h: AppToolHost): List<WanderDay> {
        val today = com.pfmap.app.trip.Dates.fromEpochMillis(System.currentTimeMillis())
        h.latestComposition()?.days?.takeIf { d -> d.isNotEmpty() && d.last().date >= today }?.let { return it }
        val store = TripStore(ctx.filesDir)
        val trip = store.loadTrip() ?: return emptyList()
        val plan = store.loadPlan() ?: return emptyList()
        return runCatching { PlanCalendar.days(trip, plan, h.tripData()) }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    fun location(ctx: Context): LatLng? {
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }?.let { LatLng(it.latitude, it.longitude) }
    }

    fun zone(ctx: Context, h: AppToolHost): String = location(ctx)?.let { Zones.at(it.lat, it.lng, h.clubs) } ?: TimeZone.getDefault().id

    /** "near DuBois, PA (41.12, -78.76) · trip day 4 of 5 …" for each message's [context] line. */
    fun contextLine(ctx: Context, h: AppToolHost): String {
        val here = location(ctx)?.let { p ->
            val town = h.clubs.minByOrNull { com.pfmap.app.trip.Geo.miles(p.lat, p.lng, it.lat, it.lng) }
            "near ${town?.city?.let { c -> "$c, ${town.state}" } ?: "here"} (${"%.3f".format(p.lat)}, ${"%.3f".format(p.lng)})"
        }
        return listOfNotNull(here, CheckIns.contextFor(tripDays(ctx, h), System.currentTimeMillis()).ifBlank { null }).joinToString(" · ")
    }

    // ---------------------------------------------------------------- background work

    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (checkInsOn(ctx)) {
            wm.enqueueUniquePeriodicWork("companion-checkins", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CheckInWorker>(30, TimeUnit.MINUTES).build())
        } else wm.cancelUniqueWork("companion-checkins")
        // Nightly memory consolidation: only while charging and idle (it runs the model).
        wm.enqueueUniquePeriodicWork("companion-dream", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DreamWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresStorageNotLow(true).build())
                .build())
    }

    private const val CHANNEL = "companion"

    fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Companion check-ins", NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(ctx, 7, Intent(ctx, MainActivity::class.java).putExtra("screen", "companion").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(42, NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_launcher).setContentTitle(title)
            .setContentText(text.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).build())
    }
}

/** A model that is never asked anything: background check-ins write messages without waking the real one. */
private object SilentModel : ChatModel {
    override val label = "none"
    override val contextTokens = 8192
    override fun complete(system: String, messages: List<ChatMessage>, tools: List<ToolSpec>, onText: (String) -> Unit) = ModelTurn("", emptyList())
}

/** Every 30 minutes: is a morning brief or an evening check-in due? */
class CheckInWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!CompanionRuntime.checkInsOn(ctx)) return Result.success()
        val h = CompanionRuntime.host(ctx)
        val days = CompanionRuntime.tripDays(ctx, h)
        if (days.isEmpty()) return Result.success()
        val ws = CompanionRuntime.workspace(ctx)
        val sentFile = File(ws.sessionsDir, "checkins.txt")
        val sent = runCatching { sentFile.readLines().toSet() }.getOrDefault(emptySet())
        val due = CheckIns.due(days, System.currentTimeMillis(), sent) ?: return Result.success()
        synchronized(CompanionRuntime.lock) {
            Companion(ws, SilentModel, tripTools = null, zone = { CompanionRuntime.zone(ctx, h) }).addProactive(due.text)
            sentFile.parentFile?.mkdirs()
            sentFile.appendText(due.key + "\n")
        }
        CompanionRuntime.notify(ctx, (ws.name() ?: "Companion") + " · " + due.title, due.text)
        return Result.success()
    }
}

/** Overnight, on the charger: consolidate daily notes into long-term memory ("dreaming"). */
class DreamWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val option = CompanionRuntime.selectedModel(ctx) ?: return Result.success()
        val store = ModelStore(ctx)
        if (!store.installed(option)) return Result.success()
        val h = CompanionRuntime.host(ctx)
        val model = LiteRtModel(store.file(option).absolutePath, ctx.cacheDir.absolutePath, option.title, option.contextTokens)
        return try {
            withContext(Dispatchers.Default) {
                synchronized(CompanionRuntime.lock) {
                    model.load()
                    Companion(CompanionRuntime.workspace(ctx), model, com.pfmap.app.tools.Tools(h), h.catalog, zone = { CompanionRuntime.zone(ctx, h) }).dream()
                }
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        } finally {
            model.close()
        }
    }
}
