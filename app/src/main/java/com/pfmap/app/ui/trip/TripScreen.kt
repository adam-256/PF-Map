package com.pfmap.app.ui.trip

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.DayKind
import com.pfmap.app.trip.PlanDay
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Problem
import com.pfmap.app.trip.Severity
import com.pfmap.app.trip.Trip

internal val CampGreen = Color(0xFF2E7D32)
internal val GymPurple = Color(0xFF6A2C91)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripScreen(vm: TripViewModel, onBack: () -> Unit) {
    val s by vm.ui.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var showEditor by rememberSaveable { mutableStateOf(false) }
    var showProblems by rememberSaveable { mutableStateOf(false) }
    var sheetDay by rememberSaveable { mutableStateOf<Int?>(null) }
    var bigMap by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var fitToken by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()

    BackHandler { if (s.selectedDay != null) vm.select(null) else onBack() }
    LaunchedEffect(Unit) { vm.refreshCustomClubs() }

    LaunchedEffect(s.message, s.diff) {
        val m = listOfNotNull(s.message, s.diff).joinToString(" · ")
        if (m.isNotEmpty()) {
            snackbar.showSnackbar(m)
            vm.consumeMessage()
        }
    }
    LaunchedEffect(s.selectedDay) {
        s.selectedDay?.let { d -> if (d >= 1) listState.animateScrollToItem((d - 1).coerceAtLeast(0)) }
    }

    var calendarDays by remember { mutableStateOf<List<com.pfmap.app.wander.WanderDay>?>(null) }
    calendarDays?.takeIf { it.isNotEmpty() }?.let { days ->
        CalendarDialog(s.trip?.name ?: "Trip", days, seed = s.trip?.name ?: "trip") { msg ->
            calendarDays = null
            msg?.let { scope.launch { snackbar.showSnackbar(it) } }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(s.trip?.name ?: "Trip", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        s.trip?.let { t ->
                            Text(
                                "${Dates.short(t.startDate)} · ${s.plan?.days?.size ?: t.targetDays} days",
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to club map") } },
                actions = {
                    IconButton(onClick = vm::undo, enabled = s.canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                    IconButton(onClick = { showEditor = true }) { Icon(Icons.Filled.Edit, "Edit trip") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Redo") }, enabled = s.canRedo, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Redo, null) },
                                onClick = { menu = false; vm.redo() })
                            DropdownMenuItem(text = { Text("Share itinerary") }, leadingIcon = { Icon(Icons.Filled.Share, null) }, onClick = {
                                menu = false
                                val t = s.trip
                                val p = s.plan
                                if (t != null && p != null) {
                                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(Intent.EXTRA_SUBJECT, t.name)
                                        .putExtra(Intent.EXTRA_TEXT, Itinerary.text(t, p, vm.camps, vm.clubs))
                                    ctx.startActivity(Intent.createChooser(send, "Share itinerary"))
                                }
                            })
                            DropdownMenuItem(text = { Text("Add to calendar") }, leadingIcon = { Icon(Icons.Filled.DateRange, null) },
                                enabled = s.plan != null, onClick = { menu = false; scope.launch { calendarDays = vm.calendarDays() } })
                            DropdownMenuItem(text = { Text("Re-check drive times") }, onClick = { menu = false; vm.replan() })
                            DropdownMenuItem(text = { Text("Reset to the original trip") }, onClick = { menu = false; vm.reset() })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(if (bigMap) 0.75f else 0.42f)) {
                TripMap(
                    lines = s.lines, markers = s.markers, selectedDay = s.selectedDay,
                    onDayTapped = { vm.select(it); sheetDay = it },
                    modifier = Modifier.fillMaxSize(), fitAllToken = fitToken,
                )
                Column(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallFloatingActionButton(onClick = { bigMap = !bigMap }) {
                        Icon(if (bigMap) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen, if (bigMap) "Smaller map" else "Bigger map")
                    }
                    SmallFloatingActionButton(onClick = { vm.select(null); fitToken++ }) { Icon(Icons.Filled.FitScreen, "Whole trip") }
                }
                if (s.busy != null) {
                    Surface(modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.inverseSurface, shadowElevation = 4.dp) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.inverseOnSurface)
                            Spacer(Modifier.width(8.dp))
                            Text(s.busy ?: "", color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            Summary(s, onProblems = { showProblems = true })
            HorizontalDivider()
            val plan = s.plan
            val trip = s.trip
            if (plan == null || trip == null || plan.days.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().weight(0.58f).padding(24.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val why = plan?.problems?.firstOrNull()?.message
                    Text(
                        when {
                            s.busy != null -> "Building your plan…"
                            why != null -> why
                            else -> "No plan yet"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge,
                    )
                    if (s.busy == null && plan != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${s.campCount} camps loaded. Try a longer daily limit, a wider morning-club radius, or including primitive sites (Edit).",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { vm.replan() }) { Text("Try again") }
                    }
                }
            } else {
                val problemDays = plan.problems.filter { it.day > 0 }.groupBy { it.day }
                LazyColumn(Modifier.fillMaxWidth().weight(if (bigMap) 0.25f else 0.58f), state = listState) {
                    items(plan.days, key = { it.day }) { d ->
                        DayRow(
                            d = d, trip = trip, vm = vm, selected = s.selectedDay == d.day,
                            problems = problemDays[d.day].orEmpty(),
                            onClick = { vm.select(d.day); sheetDay = d.day },
                        )
                        HorizontalDivider()
                    }
                    item { Spacer(Modifier.navigationBarsPadding().height(24.dp)) }
                }
            }
        }
    }

    val day = sheetDay?.let { n -> s.plan?.days?.getOrNull(n - 1) }
    if (day != null && s.trip != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        ModalBottomSheet(onDismissRequest = { sheetDay = null }, sheetState = sheetState) {
            DayDetails(vm = vm, trip = s.trip!!, plan = s.plan!!, day = day, onClose = { sheetDay = null })
        }
    }
    if (showEditor && s.trip != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showEditor = false }, sheetState = sheetState) {
            TripEditor(vm = vm, state = s)
        }
    }
    if (showProblems && s.plan != null) {
        ProblemsDialog(
            problems = s.plan!!.problems,
            onFix = { vm.applyFix(it); showProblems = false },
            onDay = { vm.select(it); sheetDay = it; showProblems = false },
            onDismiss = { showProblems = false },
        )
    }
}

@Composable
private fun Summary(s: TripUi, onProblems: () -> Unit) {
    val p = s.plan?.takeIf { it.days.isNotEmpty() } ?: return
    val errors = p.problems.count { it.severity == Severity.ERROR }
    val warns = p.problems.count { it.severity == Severity.WARN }
    val moves = p.days.count { !it.stayedPut && it.campId != null }
    val longest = p.days.maxOfOrNull { it.driveMin } ?: 0
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "${p.days.size} days · ${"%,d".format(p.totalMiles)} mi · ${p.totalDriveMin / 60} h driving",
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            )
            Text(
                "Longest day ${Planner.fmtMin(longest)} · $moves camps · legs " + p.legDays.joinToString(" + ") { "${it}d" } +
                    (s.trip?.stops?.drop(1)?.dropLast(1)?.filter { it.stayDays > 0 }?.joinToString("") { " + ${it.stayDays}d stay" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (errors + warns > 0 || p.problems.isNotEmpty()) {
            val color = when {
                errors > 0 -> MaterialTheme.colorScheme.error
                warns > 0 -> Color(0xFFB26A00)
                else -> MaterialTheme.colorScheme.primary
            }
            TextButton(onClick = onProblems) {
                Icon(if (errors + warns > 0) Icons.Filled.WarningAmber else Icons.Filled.ErrorOutline, null, tint = color, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (errors + warns > 0) "${errors + warns} to check" else "Notes", color = color)
            }
        }
    }
}

@Composable
private fun DayRow(d: PlanDay, trip: Trip, vm: TripViewModel, selected: Boolean, problems: List<Problem>, onClick: () -> Unit) {
    val gym = vm.clubs[d.gymId]
    val camp = d.campId?.let { vm.camps[it] }
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else Color.Transparent
    Row(
        Modifier.fillMaxWidth().background(bg).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(34.dp).background(if (d.legIndex % 2 == 0) GymPurple else Color(0xFF00796B), CircleShape),
            contentAlignment = Alignment.Center,
        ) { Text("${d.day}", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${Dates.short(d.date)} · ${dayTitle(d, trip)}", style = MaterialTheme.typography.labelLarge, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (d.campPinned || d.gymPinned) Icon(Icons.Filled.Lock, "Pinned", Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                if (problems.isNotEmpty()) {
                    val err = problems.any { it.severity == Severity.ERROR }
                    Icon(Icons.Filled.WarningAmber, "Needs attention", Modifier.size(16.dp),
                        tint = if (err) MaterialTheme.colorScheme.error else Color(0xFFB26A00))
                }
                Spacer(Modifier.width(6.dp))
                Text(Planner.fmtMin(d.driveMin) + if (d.verified) "" else "≈", style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (d.driveMin > trip.rules.maxDriveMin) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            Text("☀ " + (gym?.name?.removePrefix("Planet Fitness")?.trim()?.ifEmpty { gym.city }?.let { "PF $it" } ?: "Planet Fitness"),
                style = MaterialTheme.typography.bodySmall, color = GymPurple, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val nightText = when {
                camp == null -> "🏁 Arrive ${trip.stops.last().name}"
                d.stayedPut -> "⛺ Same camp · ${camp.name}"
                else -> "⛺ ${camp.name}" + if (camp.place.isNotBlank()) " · ${camp.place}" else ""
            }
            Text(nightText, style = MaterialTheme.typography.bodySmall, color = if (camp == null) MaterialTheme.colorScheme.onSurface else CampGreen,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal fun dayTitle(d: PlanDay, trip: Trip): String = when (d.dayKind) {
    DayKind.STAY -> if (d.stayedPut) "Rest day · ${d.segLabel}" else d.segLabel
    DayKind.ARRIVE -> "Arrive ${trip.stops.firstOrNull { it.id == d.visitStopId }?.name ?: ""}"
    DayKind.FINAL -> "Home to ${trip.stops.last().name}"
    DayKind.TRAVEL -> if (d.stayedPut) "Rest day · ${d.segLabel}" else d.segLabel
}

@Composable
private fun ProblemsDialog(problems: List<Problem>, onFix: (com.pfmap.app.trip.Fix) -> Unit, onDay: (Int) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Things to check") },
        text = {
            LazyColumn(Modifier.widthIn(max = 520.dp)) {
                items(problems) { p ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.Top) {
                            val tint = when (p.severity) {
                                Severity.ERROR -> MaterialTheme.colorScheme.error
                                Severity.WARN -> Color(0xFFB26A00)
                                Severity.INFO -> MaterialTheme.colorScheme.primary
                            }
                            Icon(if (p.severity == Severity.INFO) Icons.Filled.ErrorOutline else Icons.Filled.WarningAmber, null,
                                tint = tint, modifier = Modifier.size(18.dp).padding(top = 2.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(p.message, style = MaterialTheme.typography.bodyMedium)
                        }
                        Row(Modifier.padding(start = 22.dp)) {
                            if (p.day > 0) TextButton(onClick = { onDay(p.day) }) { Text("Open day ${p.day}") }
                            p.fix?.let { f -> TextButton(onClick = { onFix(f) }) { Text(f.label) } }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
