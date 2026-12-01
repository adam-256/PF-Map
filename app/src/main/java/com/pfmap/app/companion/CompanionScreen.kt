package com.pfmap.app.companion

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pfmap.app.wander.Subjects
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompanionScreen(vm: CompanionViewModel, onBack: () -> Unit) {
    val s by vm.ui.collectAsState()
    var showMemory by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    // The chat needs the keyboard to push the input up; the map screens keep their fixed layout.
    DisposableEffect(Unit) {
        val w = (ctx as? Activity)?.window
        w?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        onDispose { w?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING) }
    }
    LaunchedEffect(s.phase) {
        if (s.phase == Phase.READY && s.checkIns && Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (s.phase == Phase.READY) vm.refreshLog()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(s.name ?: "Companion", style = MaterialTheme.typography.titleMedium)
                        if (s.phase == Phase.READY) Text("${s.chosen.title} on this phone" + (if (s.backend.isNotBlank()) " · ${s.backend.uppercase(Locale.US)}" else ""),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { showMemory = true }) { Icon(Icons.Filled.Psychology, "What I know about you") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(if (s.checkIns) "Turn off check-ins" else "Turn on check-ins") }, onClick = { menu = false; vm.setCheckIns(!s.checkIns) })
                            if (s.phase == Phase.READY) DropdownMenuItem(text = { Text("Remove the model from this phone") }, onClick = { menu = false; vm.removeModel() })
                            DropdownMenuItem(text = { Text("Forget everything") }, onClick = { menu = false; confirmWipe = true })
                        }
                    }
                },
            )
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (s.phase) {
                Phase.SETUP, Phase.DOWNLOADING -> SetupPane(s, vm)
                Phase.LOADING -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("Waking up…")
                    Text("Loading ${s.chosen.title} takes a few seconds.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Phase.READY -> ChatPane(s, vm)
            }
        }
    }

    if (showMemory) MemoryDialog(vm) { showMemory = false }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false },
        title = { Text("Forget everything?") },
        text = { Text("This erases the conversation, everything it learned about you, its name and your taste. The model stays on the phone.") },
        confirmButton = { TextButton(onClick = { confirmWipe = false; vm.forgetEverything() }) { Text("Forget everything") } },
        dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Cancel") } },
    )
}

@Composable
private fun SetupPane(s: CompanionUi, vm: CompanionViewModel) {
    var token by remember { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> uri?.let { vm.importModel(it) } }
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("A travel companion that lives on your phone", style = MaterialTheme.typography.headlineSmall)
        Text("It plans with the same tools as the trip planner, remembers what you tell it and how places went, and checks in on " +
            "the road. It runs entirely on this phone: your conversations and memory never leave it, and it works without signal once the model is downloaded.",
            style = MaterialTheme.typography.bodyMedium)
        Text("Choose a model", style = MaterialTheme.typography.titleMedium)
        for (o in ModelCatalog.ALL) {
            Card(Modifier.fillMaxWidth().clickable { vm.choose(o) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = s.chosen == o, onClick = { vm.choose(o) })
                    Column(Modifier.weight(1f)) {
                        Text(o.title + (if (o == s.recommended) " · recommended for this phone" else ""), style = MaterialTheme.typography.titleSmall)
                        Text(o.blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (o.id in s.installed) Text("On this phone", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Text("This phone has ${"%.0f".format(s.ramGb)} GB of memory.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (s.phase == Phase.DOWNLOADING) {
            val (done, total) = s.progress ?: (0L to -1L)
            if (total > 0) LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (total > 0) "%.2f of %.2f GB".format(done / 1e9, total / 1e9) else "%.2f GB".format(done / 1e9), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = vm::cancelDownload) { Text("Pause") }
        } else {
            if (s.chosen.id in s.installed) {
                Button(onClick = { vm.start(s.chosen) }, modifier = Modifier.fillMaxWidth()) { Text("Start ${s.chosen.title}") }
            } else {
                Button(onClick = { vm.download() }, modifier = Modifier.fillMaxWidth()) { Text("Download ${s.chosen.title}") }
                Text("A large download: use Wi-Fi. It resumes if interrupted.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("I already have the .litertlm file") }
            }
        }

        if (s.needsToken) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This model asks you to accept Google's Gemma terms first", style = MaterialTheme.typography.titleSmall)
                Text("Open the model page, sign in to Hugging Face (free), accept the terms, then create a read access token " +
                    "(Settings → Access Tokens) and paste it here. It's only sent to huggingface.co.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.chosen.page))) }) { Text("Open the model page") }
                OutlinedTextField(token, { token = it }, label = { Text("Hugging Face token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = { vm.setToken(token); vm.download() }, enabled = token.isNotBlank()) { Text("Save and download") }
            }
        }
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun ChatPane(s: CompanionUi, vm: CompanionViewModel) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { vm.send(it) }
        }
    }
    val items = s.messages.filter { it.role != "tool" && it.text.isNotBlank() }
    LaunchedEffect(items.size, s.streaming.length, s.activity.size) {
        val n = items.size + (if (s.busy) 1 else 0)
        if (n > 0) list.animateScrollToItem(n - 1)
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (items.isEmpty()) item {
                Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Say hello. On your first chat it'll ask what to call it, then get to know how you travel.", style = MaterialTheme.typography.bodyMedium)
                    for (q in listOf("Hi! What should I call you?", "Plan a few days southwest of here with rocks and moss", "Remember that I sleep in my car and DoorDash 35 hours a week")) {
                        AssistChip(onClick = { vm.send(q) }, label = { Text(q) })
                    }
                }
            }
            items(items) { m -> Bubble(m) }
            if (s.busy) item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    s.activity.forEach { Text("· $it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (s.streaming.isNotBlank()) Bubble(UiMsg("assistant", s.streaming))
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                        Text("Thinking…", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp)) }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(input, { input = it }, placeholder = { Text("Message") }, modifier = Modifier.weight(1f), maxLines = 5)
            IconButton(onClick = {
                voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
            }, enabled = !s.busy) { Icon(Icons.Filled.Mic, "Speak") }
            if (s.busy) IconButton(onClick = vm::stop) { Icon(Icons.Filled.Stop, "Stop") }
            else IconButton(onClick = { vm.send(input); input = "" }, enabled = input.isNotBlank()) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }
}

@Composable
private fun Bubble(m: UiMsg) {
    val mine = m.role == "user"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (m.proactive) Text("Check-in", style = MaterialTheme.typography.labelSmall, fontStyle = FontStyle.Italic, color = MaterialTheme.colorScheme.primary)
                Text(m.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun MemoryDialog(vm: CompanionViewModel, onClose: () -> Unit) {
    var view by remember { mutableStateOf<MemoryView?>(null) }
    var tab by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { view = vm.memory() }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                    Text("What it knows", style = MaterialTheme.typography.titleLarge)
                }
                val tabs = listOf("About you", "Taste", "Long-term", "Days", "Its soul")
                ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) { tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) } }
                val v = view ?: run { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (tab) {
                        0 -> EditableFile("USER.md", v.user, "Directives it follows about you. Edit or delete anything.") { vm.saveFile("USER.md", it); scope.launch { view = vm.memory() } }
                        1 -> {
                            Text("How much you like each kind of place. Ratings you give it move these; you can set them directly too.", style = MaterialTheme.typography.bodySmall)
                            for (def in Subjects.ALL) {
                                var w by remember(def.key, v) { mutableStateOf((v.taste[def.key] ?: 0.0).toFloat()) }
                                Column {
                                    Row { Text(def.label, Modifier.weight(1f)); Text("%.2f".format(w), style = MaterialTheme.typography.labelMedium) }
                                    Slider(value = w, onValueChange = { w = it }, valueRange = -1f..1f, onValueChangeFinished = { vm.setTaste(def.key, w.toDouble()) })
                                }
                            }
                        }
                        2 -> EditableFile("MEMORY.md", v.memory, "Durable facts and decisions.") { vm.saveFile("MEMORY.md", it); scope.launch { view = vm.memory() } }
                        3 -> {
                            if (v.dreams.lines().count { it.startsWith("## ") } > 0) {
                                Text("Nightly reviews", style = MaterialTheme.typography.titleSmall)
                                Text(v.dreams.substringAfter("\n\n").trim(), style = MaterialTheme.typography.bodySmall)
                                HorizontalDivider()
                            }
                            if (v.days.isEmpty()) Text("No daily notes yet.")
                            for ((name, text) in v.days) {
                                Text(name, style = MaterialTheme.typography.titleSmall)
                                Text(text.substringAfter("\n\n").trim(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        4 -> {
                            EditableFile("IDENTITY.md", v.identity, "Its name, vibe and emoji.") { vm.saveFile("IDENTITY.md", it); scope.launch { view = vm.memory() } }
                            EditableFile("SOUL.md", v.soul, "Its persona and boundaries. It may suggest changes; you have the last word.") { vm.saveFile("SOUL.md", it); scope.launch { view = vm.memory() } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditableFile(name: String, text: String, hint: String, onSave: (String) -> Unit) {
    var draft by remember(name, text) { mutableStateOf(text) }
    Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedTextField(draft, { draft = it }, modifier = Modifier.fillMaxWidth(), label = { Text(name) }, minLines = 6)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { onSave(draft) }, enabled = draft != text) { Text("Save") }
        if (draft != text) TextButton(onClick = { draft = text }) { Text("Undo changes") }
    }
}
