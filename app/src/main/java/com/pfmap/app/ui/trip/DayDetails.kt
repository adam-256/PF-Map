package com.pfmap.app.ui.trip

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pfmap.app.data.Club
import com.pfmap.app.data.Hours
import com.pfmap.app.trip.Alternative
import com.pfmap.app.trip.Camp
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.Plan
import com.pfmap.app.trip.PlanDay
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Trip
import com.pfmap.app.ui.Launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private enum class Mode { DETAILS, SWAP_CAMP, SWAP_GYM }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DayDetails(vm: TripViewModel, trip: Trip, plan: Plan, day: PlanDay, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var mode by remember(day.day) { mutableStateOf(Mode.DETAILS) }
    val gym = vm.clubs[day.gymId]
    val camp = day.campId?.let { vm.camps[it] }
    val prevCamp = plan.days.getOrNull(day.day - 2)?.campId?.let { vm.camps[it] }
    val visit = trip.stops.firstOrNull { it.id == day.visitStopId }

    if (mode != Mode.DETAILS) {
        Alternatives(vm, day, mode == Mode.SWAP_CAMP, onBack = { mode = Mode.DETAILS }, onPick = { alt ->
            alt.campId?.let { vm.chooseCamp(day.day, it) }
            alt.gymId?.let { vm.chooseGym(day.day, it) }
            onClose()
        })
        return
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
        Text("Day ${day.day} · ${Dates.short(day.date)}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            dayTitle(day, trip) + " · ${Planner.fmtMin(day.driveMin)}${if (day.verified) "" else " (estimated)"} · ${day.miles} mi",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        // 1. Where the day starts
        Step(Icons.Filled.Place, Color.Gray, if (day.day == 1) "Leave ${trip.stops.first().name}" else "Wake up at ${prevCamp?.name ?: "camp"}", null)

        // 2. Morning Planet Fitness
        val toGym = day.legs.firstOrNull()?.let { (it.minutes * (1 + trip.rules.padPercent / 100.0)).roundToInt() }
        Step(Icons.Filled.FitnessCenter, GymPurple, gym?.name ?: "Planet Fitness",
            listOfNotNull(gym?.fullAddress?.ifBlank { null }, toGym?.let { "$it min drive" }).joinToString(" · "))
        gym?.let { g ->
            val hours = Hours.humanize(g.hours)
            if (hours.isNotEmpty()) Row(Modifier.padding(start = 34.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Schedule, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(hours.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow(Modifier.padding(start = 30.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AssistChip(onClick = { mode = Mode.SWAP_GYM }, label = { Text("Other clubs") }, leadingIcon = { Icon(Icons.Filled.SwapHoriz, null, Modifier.size(16.dp)) })
                AssistChip(onClick = { vm.avoidGym(g.id); onClose() }, label = { Text("Never use") }, leadingIcon = { Icon(Icons.Filled.Block, null, Modifier.size(16.dp)) })
            }
        }

        // 3. Visit
        if (visit != null) Step(Icons.Filled.Flag, MaterialTheme.colorScheme.primary,
            if (camp == null) "Arrive in ${visit.name}" else "Visit ${visit.name}", null)

        // 4. Night
        if (camp != null) {
            Step(Icons.Filled.Terrain, CampGreen, camp.name, listOf(camp.sourceLabel, camp.place).filter { it.isNotBlank() }.joinToString(" · "))
            CampFacts(camp, day)
            FlowRow(Modifier.padding(start = 30.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AssistChip(onClick = { mode = Mode.SWAP_CAMP }, label = { Text("Other camps") }, leadingIcon = { Icon(Icons.Filled.SwapHoriz, null, Modifier.size(16.dp)) })
                AssistChip(onClick = { vm.avoidCamp(camp.id); onClose() }, label = { Text("Never use") }, leadingIcon = { Icon(Icons.Filled.Block, null, Modifier.size(16.dp)) })
                if (camp.url.isNotBlank()) AssistChip(onClick = { Launch.open(ctx, camp.url) }, label = { Text("Info page") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp)) })
            }
        }

        Spacer(Modifier.height(16.dp))
        Button(onClick = { navigateDay(ctx, day) }, modifier = Modifier.fillMaxWidth().height(50.dp)) {
            Icon(Icons.Filled.Directions, null)
            Spacer(Modifier.width(8.dp))
            Text("Navigate this day in Google Maps")
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val pinned = day.campPinned || day.gymPinned
            OutlinedButton(onClick = { if (pinned) vm.unpinDay(day.day) else vm.pinDay(day.day) }, modifier = Modifier.weight(1f)) {
                Icon(if (pinned) Icons.Filled.LockOpen else Icons.Filled.Lock, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (pinned) "Unpin day" else "Pin this day")
            }
            OutlinedButton(onClick = { vm.lockThrough(day.day) }, modifier = Modifier.weight(1f)) {
                Text("Keep days 1–${day.day}", maxLines = 1)
            }
        }
        Text(
            "Pinned choices stay put when anything else changes. “Keep days 1–${day.day}” is handy on the road: " +
                "it freezes what you've done and re-plans only what's ahead.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun Step(icon: ImageVector, tint: Color, title: String, subtitle: String?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CampFacts(camp: Camp, day: PlanDay) {
    val facts = buildList {
        if (day.stayedPut) add("Same camp as last night")
        add(com.pfmap.app.trip.CampFacts.summary(camp).replaceFirstChar { it.uppercase() })
        if (camp.land.isNotBlank() && camp.land != camp.area) add("On ${camp.land}")
        if (camp.road > 150) add("About ${camp.road} m from the nearest paved or graded road; expect a dirt track")
        if (camp.season.isNotBlank()) add("Season: ${camp.season}")
        if (camp.note.isNotBlank()) add(camp.note)
        add(String.format(Locale.US, "%.5f, %.5f", camp.lat, camp.lng))
    }
    Column(Modifier.padding(start = 34.dp, bottom = 4.dp)) {
        facts.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun Alternatives(vm: TripViewModel, day: PlanDay, camps: Boolean, onBack: () -> Unit, onPick: (Alternative) -> Unit) {
    var list by remember { mutableStateOf<List<Alternative>?>(null) }
    LaunchedEffect(day.day, camps) {
        list = withContext(Dispatchers.Default) { if (camps) vm.campAlternatives(day.day) else vm.gymAlternatives(day.day) }
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Column {
                Text(if (camps) "Camps for night ${day.day}" else "Clubs for the morning of day ${day.day}",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(if (camps) "Within today's and tomorrow's driving limits" else "Near where you wake up",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val l = list
        when {
            l == null -> Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            l.isEmpty() -> Text("No other options fit the limits.", Modifier.padding(20.dp))
            else -> LazyColumn(Modifier.heightIn(max = 520.dp)) {
                items(l) { a ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !a.current) { onPick(a) }.padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(a.title + if (a.current) "  (current)" else "", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(a.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                "Day ${day.day}: ${Planner.fmtMin(a.driveMin)}" + if (a.nextDriveMin >= 0) " · next day ${Planner.fmtMin(a.nextDriveMin)}" else "",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (!a.current) {
                            val sign = if (a.deltaMin > 0) "+" else if (a.deltaMin < 0) "−" else "±"
                            Text("$sign${Planner.fmtMin(kotlin.math.abs(a.deltaMin))}",
                                color = if (a.deltaMin <= 0) CampGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
        TextButton(onClick = onBack, modifier = Modifier.padding(start = 12.dp)) { Text("Keep the current choice") }
    }
}

/** Opens Google Maps with the whole day as one route: (camp) -> club -> (stop) -> camp. */
private fun navigateDay(ctx: android.content.Context, day: PlanDay) {
    val pts: List<LatLng> = buildList {
        day.legs.forEachIndexed { i, l -> if (i == 0) add(l.from); add(l.to) }
    }
    if (pts.size < 2) return
    fun f(p: LatLng) = String.format(Locale.US, "%.6f,%.6f", p.lat, p.lng)
    val url = "https://www.google.com/maps/dir/?api=1&travelmode=driving&origin=${f(pts.first())}&destination=${f(pts.last())}" +
        if (pts.size > 2) "&waypoints=" + Uri.encode(pts.subList(1, pts.size - 1).joinToString("|") { f(it) }) else ""
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        Launch.open(ctx, url)
    }
}

/** Plain-text itinerary for sharing. */
object Itinerary {
    fun text(trip: Trip, plan: Plan, camps: Map<String, Camp>, clubs: Map<String, Club>): String = buildString {
        appendLine("${trip.name} — ${plan.days.size} days from ${Dates.short(trip.startDate)}")
        appendLine("${"%,d".format(plan.totalMiles)} mi · ${plan.totalDriveMin / 60} h driving · max ${Planner.fmtMin(trip.rules.maxDriveMin)}/day")
        appendLine()
        for (d in plan.days) {
            appendLine("Day ${d.day} · ${Dates.short(d.date)} · ${dayTitle(d, trip)} · ${Planner.fmtMin(d.driveMin)}, ${d.miles} mi")
            clubs[d.gymId]?.let { appendLine("  Morning: ${it.name}, ${it.fullAddress}") }
            val c = d.campId?.let { camps[it] }
            if (c != null) {
                appendLine("  Night: ${c.name}${if (c.place.isNotBlank()) " (${c.place})" else ""}" + if (d.stayedPut) " — same camp" else "")
                appendLine(String.format(Locale.US, "    https://www.google.com/maps/search/?api=1&query=%.5f,%.5f", c.lat, c.lng))
            } else appendLine("  Arrive: ${trip.stops.last().name}")
        }
        appendLine()
        append("Planned with Cloud Wandering. Camp data: USFS, BLM & OpenStreetMap contributors. Check local rules and closures before camping.")
    }
}
