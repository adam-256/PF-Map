package com.pfmap.app.ui.trip

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.Leg
import com.pfmap.app.trip.LegMode
import com.pfmap.app.trip.Pace
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Rules
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Where a place picked in the search dialog goes. */
private sealed interface PlaceTarget {
    data class Insert(val before: Int) : PlaceTarget
    data class Replace(val index: Int) : PlaceTarget
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripEditor(vm: TripViewModel, state: TripUi) {
    val trip = state.trip ?: return
    val plan = state.plan
    var pickDate by remember { mutableStateOf(false) }
    var placeTarget by remember { mutableStateOf<PlaceTarget?>(null) }
    var name by remember(trip.name) { mutableStateOf(trip.name) }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
        Text("Edit trip", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("Every change re-plans right away. Undo is in the top bar.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(name, { name = it; vm.setName(it) }, label = { Text("Trip name") }, singleLine = true, modifier = Modifier.fillMaxWidth())

        Section("Timeline")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { pickDate = true }) {
                Icon(Icons.Filled.CalendarMonth, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Starts ${Dates.short(trip.startDate)}")
            }
            Spacer(Modifier.weight(1f))
            Stepper("${trip.targetDays} days", onMinus = { vm.setTargetDays(trip.targetDays - 1) }, onPlus = { vm.setTargetDays(trip.targetDays + 1) })
        }
        if (trip.legs.none { it.mode == LegMode.FILL }) {
            Hint("No leg is set to “Fill”, so the trip length is the sum of the legs (${plan?.days?.size ?: "?"} days).")
        }

        Section("Route")
        trip.stops.forEachIndexed { i, stop ->
            val isEnd = i == 0 || i == trip.stops.lastIndex
            Card(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { placeTarget = PlaceTarget.Replace(i) }) {
                            Text(when (i) { 0 -> "Start"; trip.stops.lastIndex -> "End"; else -> "Stop $i" },
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Text(stop.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Tap to change place", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!isEnd) {
                            IconButton(onClick = { vm.moveStop(i, -1) }, enabled = i > 1) { Icon(Icons.Filled.ArrowUpward, "Earlier") }
                            IconButton(onClick = { vm.moveStop(i, 1) }, enabled = i < trip.stops.lastIndex - 1) { Icon(Icons.Filled.ArrowDownward, "Later") }
                            IconButton(onClick = { vm.removeStop(i) }) { Icon(Icons.Filled.Delete, "Remove stop") }
                        }
                    }
                    if (!isEnd) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (stop.stayDays == 0) "Pass through" else "Stay ${stop.stayDays} day${if (stop.stayDays == 1) "" else "s"} (${stop.stayDays + 1} nights)",
                                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Stepper(null, onMinus = { vm.setStayDays(i, stop.stayDays - 1) }, onPlus = { vm.setStayDays(i, stop.stayDays + 1) })
                        }
                        if (stop.stayDays > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Camps within ${stop.radiusMin} min", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Stepper(null, onMinus = { vm.setStopRadius(i, stop.radiusMin - 15) }, onPlus = { vm.setStopRadius(i, stop.radiusMin + 15) })
                        }
                    }
                }
            }
            if (i < trip.legs.size) {
                LegRow(i, trip.legs[i], plan?.legDays?.getOrNull(i), trip.stops[i + 1].name, onChange = { vm.setLeg(i, it) })
            }
        }
        TextButton(onClick = { placeTarget = PlaceTarget.Insert(trip.stops.lastIndex) }) {
            Icon(Icons.Filled.Add, null)
            Spacer(Modifier.width(6.dp))
            Text("Add a stop before ${trip.stops.last().name.substringBefore(",")}")
        }

        Section("Daily rules")
        RulesEditor(trip.rules, vm.campsPassing(trip.rules), vm::setRules)

        Section("Your choices")
        val pinned = trip.pins.size
        val avoided = trip.avoidCamps.size + trip.avoidGyms.size
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$pinned pinned day${if (pinned == 1) "" else "s"}", Modifier.weight(1f))
            TextButton(onClick = vm::clearPins, enabled = pinned > 0) { Text("Unpin all") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$avoided place${if (avoided == 1) "" else "s"} set to never use", Modifier.weight(1f))
            TextButton(onClick = vm::clearAvoids, enabled = avoided > 0) { Text("Allow all") }
        }
        Hint("Pin a day or swap a camp/club from any day in the list. ${state.campCount} camps loaded · ${state.campSource}")

        Section("Your own camp spots")
        Text(
            "Import spots from a GPX, KML or CSV file, for example places you saved or downloaded from your own " +
                "iOverlander, Campendium or Google My Maps account. They stay on this phone, count as confirmed " +
                "spots, and the planner can use them.",
            style = MaterialTheme.typography.bodySmall,
        )
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importCamps) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import a file") }
            Spacer(Modifier.weight(1f))
            if (state.importedCount > 0) TextButton(onClick = vm::clearImportedCamps) { Text("Remove ${state.importedCount}") }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = vm::reset) { Text("Reset to Syracuse → Albuquerque → Derry") }
    }

    if (pickDate) {
        val dp = rememberDatePickerState(initialSelectedDateMillis = Dates.epochMillis(trip.startDate))
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    dp.selectedDateMillis?.let { vm.setStartDate(Dates.fromEpochMillis(it)) }
                    pickDate = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("Cancel") } },
        ) { DatePicker(dp) }
    }

    placeTarget?.let { target ->
        PlaceSearchDialog(
            vm = vm,
            title = when (target) {
                is PlaceTarget.Insert -> "Add a stop"
                is PlaceTarget.Replace -> "Change ${trip.stops.getOrNull(target.index)?.name ?: "stop"}"
            },
            onDismiss = { placeTarget = null },
            onPick = { place ->
                when (target) {
                    is PlaceTarget.Insert -> vm.addStop(place, target.before)
                    is PlaceTarget.Replace -> vm.replaceStop(target.index, place)
                }
                placeTarget = null
            },
        )
    }
}

@Composable
private fun LegRow(i: Int, leg: Leg, resolved: Int?, toName: String, onChange: (Leg) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 2.dp, bottom = 6.dp)) {
        Text("↓ To ${toName.substringBefore(",")}: ${resolved?.takeIf { it > 0 }?.let { "$it day${if (it == 1) "" else "s"}" } ?: "…"} of travel",
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(leg.mode == LegMode.FILL, onClick = { onChange(leg.copy(mode = LegMode.FILL)) }, label = { Text("Fill") })
            FilterChip(leg.mode == LegMode.FASTEST, onClick = { onChange(leg.copy(mode = LegMode.FASTEST)) }, label = { Text("Fastest") })
            FilterChip(leg.mode == LegMode.FIXED, onClick = { onChange(Leg(LegMode.FIXED, resolved ?: leg.days)) }, label = { Text("Fixed") })
            if (leg.mode == LegMode.FIXED) {
                Stepper(null, onMinus = { onChange(leg.copy(days = (leg.days - 1).coerceAtLeast(1))) }, onPlus = { onChange(leg.copy(days = leg.days + 1)) })
            }
        }
        Text(
            when (leg.mode) {
                LegMode.FILL -> "Takes the days left over to reach the trip length."
                LegMode.FASTEST -> "As few days as the daily driving limit allows."
                LegMode.FIXED -> "Exactly ${leg.days} day${if (leg.days == 1) "" else "s"}."
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (i >= 0) HorizontalDivider(Modifier.padding(top = 6.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RulesEditor(rules: Rules, campCount: Pair<Int, Int>?, onChange: (Rules) -> Unit) {
    var drive by remember(rules.maxDriveMin) { mutableFloatStateOf(rules.maxDriveMin.toFloat()) }
    var gym by remember(rules.maxToGymMin) { mutableFloatStateOf(rules.maxToGymMin.toFloat()) }
    var padPct by remember(rules.padPercent) { mutableFloatStateOf(rules.padPercent.toFloat()) }

    Label("Max driving per day: ${Planner.fmtMin(drive.roundToInt())}")
    Slider(drive, { drive = (it / 15).roundToInt() * 15f }, valueRange = 120f..600f, steps = 31,
        onValueChangeFinished = { onChange(rules.copy(maxDriveMin = drive.roundToInt())) })

    Label("Morning Planet Fitness within ${gym.roundToInt()} min of camp")
    Slider(gym, { gym = (it / 5).roundToInt() * 5f }, valueRange = 10f..120f, steps = 21,
        onValueChangeFinished = { onChange(rules.copy(maxToGymMin = gym.roundToInt())) })

    Label("Pad router drive times by ${padPct.roundToInt()}%")
    Slider(padPct, { padPct = it.roundToInt().toFloat() }, valueRange = 0f..40f, steps = 39,
        onValueChangeFinished = { onChange(rules.copy(padPercent = padPct.roundToInt())) })
    Hint("Covers fuel, food and slow forest roads. The daily limit applies to the padded time.")

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Text("Up to ${rules.maxNightsPerCamp} night${if (rules.maxNightsPerCamp == 1) "" else "s"} in a row at one camp", Modifier.weight(1f))
        Stepper(null, onMinus = { onChange(rules.copy(maxNightsPerCamp = (rules.maxNightsPerCamp - 1).coerceAtLeast(1))) },
            onPlus = { onChange(rules.copy(maxNightsPerCamp = (rules.maxNightsPerCamp + 1).coerceAtMost(14))) })
    }

    Label("Pace")
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Pace.entries.forEachIndexed { i, p ->
            SegmentedButton(selected = rules.pace == p, onClick = { onChange(rules.copy(pace = p)) },
                shape = SegmentedButtonDefaults.itemShape(i, Pace.entries.size)) { Text(p.label, maxLines = 1) }
        }
    }
    Hint(rules.pace.blurb)

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Confirmed dispersed sites only")
            Text("USFS dispersed areas/roads and sites mapped as dispersed. Off = also free primitive sites.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(rules.verifiedOnly, { onChange(rules.copy(verifiedOnly = it)) })
    }
    RuleSwitch("Car can reach the site", "Drop sites you'd park near and walk to (more than ~60 m from a drivable road, or mapped as walk-in).",
        rules.driveInOnly) { onChange(rules.copy(driveInOnly = it)) }
    RuleSwitch("Sleeping in a vehicle allowed", "Only sites where the managing agency allows camping in a car or van. Sites whose rules aren't known are dropped.",
        rules.vehicleOnly) { onChange(rules.copy(vehicleOnly = it)) }
    RuleSwitch("Free sites only", "Drop paid sites, such as Pennsylvania state forest roadside sites (\$10/night residents, \$15 others).",
        rules.freeOnly) { onChange(rules.copy(freeOnly = it)) }
    campCount?.let { (ok, total) -> Hint("$ok of $total camps pass these filters.") }
}

@Composable
private fun RuleSwitch(title: String, blurb: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, onChange)
    }
}

@Composable
private fun PlaceSearchDialog(vm: TripViewModel, title: String, onDismiss: () -> Unit, onPick: (PlaceResult) -> Unit) {
    var q by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<PlaceResult>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(q) {
        if (q.trim().length < 2) { results = emptyList(); return@LaunchedEffect }
        delay(450)
        loading = true
        results = runCatching { vm.searchPlaces(q) }.getOrDefault(emptyList())
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(q, { q = it }, singleLine = true, label = { Text("City, place or address") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) }, modifier = Modifier.fillMaxWidth())
                if (loading) CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), strokeWidth = 2.dp)
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(results) { r ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(r) }.padding(vertical = 10.dp)) {
                            Text(r.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (r.detail.isNotBlank()) Text(r.detail, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(18.dp))
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Stepper(label: String?, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onMinus) { Icon(Icons.Filled.Remove, "Less") }
        if (label != null) Text(label, style = MaterialTheme.typography.titleSmall)
        IconButton(onClick = onPlus) { Icon(Icons.Filled.Add, "More") }
    }
}
