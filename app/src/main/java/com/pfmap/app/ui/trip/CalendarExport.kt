package com.pfmap.app.ui.trip

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.pfmap.app.trip.Dates
import com.pfmap.app.wander.Ics
import com.pfmap.app.wander.WanderDay
import java.io.File

/**
 * Puts a trip on a calendar on the phone. A calendar synced from Google ("Cloud Wandering", made once
 * on calendar.google.com) gets the events and syncs them up by itself: no sign-in or keys in this app.
 */
object CalendarExport {
    const val DEFAULT_NAME = "Cloud Wandering"
    private const val UID_SUFFIX = "@cloudwandering"

    data class Cal(val id: Long, val name: String, val account: String, val local: Boolean)

    fun hasPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Calendars the user can write to, the one named like [preferred] first. */
    fun writable(ctx: Context, preferred: String = DEFAULT_NAME): List<Cal> {
        val out = ArrayList<Cal>()
        val proj = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.CALENDAR_ACCESS_LEVEL)
        ctx.contentResolver.query(Calendars.CONTENT_URI, proj, "${Calendars.CALENDAR_ACCESS_LEVEL} >= ?", arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                out += Cal(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(), c.getString(3) == CalendarContract.ACCOUNT_TYPE_LOCAL)
            }
        }
        return out.sortedWith(compareByDescending<Cal> { it.name.equals(preferred, true) }.thenBy { it.local }.thenBy { it.name.lowercase() })
    }

    /** A calendar that lives only on this phone (for people without a Google calendar to sync). */
    fun createLocal(ctx: Context, name: String = DEFAULT_NAME): Long? {
        val account = "Cloud Wandering"
        val uri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val v = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, name)
            put(Calendars.CALENDAR_DISPLAY_NAME, name)
            put(Calendars.CALENDAR_COLOR, Color.rgb(0x4A, 0x7C, 0x9E))
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
        }
        return ctx.contentResolver.insert(uri, v)?.let { ContentUris.parseId(it) }
    }

    /**
     * Writes [days] into calendar [calId]. Events this app wrote earlier for the same dates are replaced,
     * so exporting again after an edit doesn't leave duplicates. Returns how many events were written.
     */
    fun write(ctx: Context, calId: Long, days: List<WanderDay>, seed: String): Int {
        if (days.isEmpty()) return 0
        val from = Dates.epochMillis(days.first().date) - 86_400_000L
        val to = Dates.epochMillis(days.last().date) + 2 * 86_400_000L
        // One transaction: remove this app's earlier events for these dates, then add the new ones.
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newDelete(Events.CONTENT_URI)
            .withSelection("${Events.CALENDAR_ID} = ? AND ${Events.UID_2445} LIKE ? AND ${Events.DTSTART} >= ? AND ${Events.DTSTART} <= ?",
                arrayOf(calId.toString(), "%$UID_SUFFIX", from.toString(), to.toString())).build()
        for (d in days) {
            val day = ContentValues().apply {
                put(Events.CALENDAR_ID, calId)
                put(Events.TITLE, "Day ${d.day} · ${d.area.replaceFirstChar { it.uppercase() }}")
                put(Events.DESCRIPTION, summary(d))
                put(Events.ALL_DAY, 1)
                put(Events.DTSTART, Dates.epochMillis(d.date))
                put(Events.DTEND, Dates.epochMillis(d.date) + 86_400_000L)
                put(Events.EVENT_TIMEZONE, "UTC")
                put(Events.AVAILABILITY, Events.AVAILABILITY_FREE)
                put(Events.UID_2445, Ics.uid(seed, d.date, "day"))
            }
            ops += ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(day).build()
            for (e in d.events) {
                val v = ContentValues().apply {
                    put(Events.CALENDAR_ID, calId)
                    put(Events.TITLE, e.title)
                    put(Events.DTSTART, e.startUtc)
                    put(Events.DTEND, e.endUtc)
                    put(Events.EVENT_TIMEZONE, d.timeZone)
                    val loc = listOf(e.place, e.lat?.let { "%.5f,%.5f".format(java.util.Locale.US, it, e.lng) }).filter { !it.isNullOrBlank() }.joinToString(" · ")
                    if (loc.isNotBlank()) put(Events.EVENT_LOCATION, loc)
                    val notes = listOfNotNull(e.notes.ifBlank { null }, e.lat?.let { "Directions: https://www.google.com/maps/dir/?api=1&destination=${"%.5f,%.5f".format(java.util.Locale.US, it, e.lng)}" })
                    if (notes.isNotEmpty()) put(Events.DESCRIPTION, notes.joinToString("\n"))
                    put(Events.AVAILABILITY, if (e.kind == "camp") Events.AVAILABILITY_FREE else Events.AVAILABILITY_BUSY)
                    put(Events.UID_2445, Ics.uid(seed, d.date, e.start + e.kind + e.title))
                }
                ops += ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(v).build()
            }
        }
        return ctx.contentResolver.applyBatch(CalendarContract.AUTHORITY, ops).count { it.uri != null }
    }

    private fun summary(d: WanderDay): String = buildList {
        add(d.sun.describe())
        d.gym?.let { add("Planet Fitness: ${it.name}, ${it.address}") }
        d.camp?.let { add("Camp: ${it.name} · ${it.source}" + (if (it.land.isNotBlank()) " · ${it.land}" else "")) }
        addAll(d.notes)
    }.joinToString("\n")

    /** An .ics file for any calendar app (Google Calendar on the web: Settings → Import). */
    fun shareIcs(ctx: Context, name: String, days: List<WanderDay>, seed: String) {
        val dir = File(ctx.cacheDir, "calendars").apply { mkdirs() }
        val f = File(dir, name.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').ifBlank { "trip" } + ".ics")
        f.writeText(Ics.calendar(DEFAULT_NAME, days, seed))
        val uri: Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND).setType("text/calendar").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Share calendar file"))
    }
}

/** Picks a calendar (asking for calendar access first) and writes the trip into it. */
@Composable
fun CalendarDialog(tripName: String, days: List<WanderDay>, seed: String, onDone: (String?) -> Unit) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(CalendarExport.hasPermission(ctx)) }
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        granted = res.values.all { it }
        asked = true
    }
    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
    }
    var cals by remember { mutableStateOf<List<CalendarExport.Cal>>(emptyList()) }
    LaunchedEffect(granted) { if (granted) cals = withContext(Dispatchers.IO) { runCatching { CalendarExport.writable(ctx) }.getOrDefault(emptyList()) } }

    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun writeTo(id: Long?, name: String) {
        if (busy) return
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val cal = id ?: CalendarExport.createLocal(ctx) ?: error("couldn't create a calendar on this phone")
                    CalendarExport.write(ctx, cal, days, seed)
                }
            }
            busy = false
            onDone(r.fold({ "$it events added to “$name”" }, { "Couldn't write to the calendar: ${it.message}" }))
        }
    }

    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text("Add to calendar") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${days.size} days of $tripName: a summary each day plus timed showers, drives and camps. Writing again replaces the earlier copy.",
                    style = MaterialTheme.typography.bodyMedium)
                if (busy) Text("Writing…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (!granted) {
                    Text(if (asked) "Calendar access was declined. You can still share an .ics file." else "Asking for calendar access…",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if (cals.none { it.name.equals(CalendarExport.DEFAULT_NAME, true) }) {
                        Text("Tip: create a calendar named “${CalendarExport.DEFAULT_NAME}” at calendar.google.com; once it syncs to this phone it shows up first here.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider()
                    cals.forEach { c ->
                        Column(Modifier.fillMaxWidth().clickable { writeTo(c.id, c.name) }.padding(vertical = 8.dp)) {
                            Text(c.name, style = MaterialTheme.typography.bodyLarge)
                            Text(if (c.local) "On this phone only" else c.account, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (cals.none { it.name.equals(CalendarExport.DEFAULT_NAME, true) }) {
                        Column(Modifier.fillMaxWidth().clickable { writeTo(null, CalendarExport.DEFAULT_NAME) }.padding(vertical = 8.dp)) {
                            Text("New “${CalendarExport.DEFAULT_NAME}” calendar", style = MaterialTheme.typography.bodyLarge)
                            Text("On this phone only (doesn't sync)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { CalendarExport.shareIcs(ctx, tripName, days, seed); onDone(null) }) { Text("Share .ics file") }
        },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}
