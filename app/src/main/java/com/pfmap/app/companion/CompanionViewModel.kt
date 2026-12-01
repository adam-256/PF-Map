package com.pfmap.app.companion

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pfmap.app.tools.Tools
import com.pfmap.app.wander.Subjects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Phase { SETUP, DOWNLOADING, LOADING, READY }

data class UiMsg(val role: String, val text: String, val proactive: Boolean = false, val at: Long = 0)

data class CompanionUi(
    val phase: Phase = Phase.SETUP,
    val recommended: ModelOption = ModelCatalog.GEMMA4_E4B,
    val chosen: ModelOption = ModelCatalog.GEMMA4_E4B,
    val installed: Set<String> = emptySet(),
    val ramGb: Double = 0.0,
    val progress: Pair<Long, Long>? = null,
    val needsToken: Boolean = false,
    val messages: List<UiMsg> = emptyList(),
    /** The reply being written right now. */
    val streaming: String = "",
    /** What the companion is doing right now ("Searching memory…"). */
    val activity: List<String> = emptyList(),
    val busy: Boolean = false,
    val name: String? = null,
    val backend: String = "",
    val error: String? = null,
    val checkIns: Boolean = true,
)

/** Memory as the person sees and edits it. */
data class MemoryView(
    val user: String, val memory: String, val soul: String, val identity: String,
    val taste: Map<String, Double>, val days: List<Pair<String, String>>, val dreams: String,
)

class CompanionViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ModelStore(app)
    private val _ui = MutableStateFlow(CompanionUi())
    val ui: StateFlow<CompanionUi> = _ui.asStateFlow()
    private var model: LiteRtModel? = null
    private var companion: Companion? = null
    private var download: Job? = null
    @Volatile private var cancelDownload = false

    init {
        val rec = ModelCatalog.recommended(app)
        val chosen = CompanionRuntime.selectedModel(app) ?: rec
        _ui.update {
            it.copy(recommended = rec, chosen = chosen, ramGb = ModelCatalog.totalRamGb(app), checkIns = CompanionRuntime.checkInsOn(app),
                installed = ModelCatalog.ALL.filter { o -> store.installed(o) }.map { o -> o.id }.toSet(),
                messages = readLog(), name = CompanionRuntime.workspace(app).also { ws -> ws.seed() }.name())
        }
        CompanionRuntime.schedule(app)
        if (CompanionRuntime.selectedModel(app) != null && store.installed(chosen)) start(chosen)
    }

    private fun readLog(): List<UiMsg> = Companion.readJsonl(java.io.File(CompanionRuntime.workspace(getApplication()).sessionsDir, "log.jsonl"))
        .map { UiMsg(it.role, it.text, it.proactive, it.at) }

    fun choose(o: ModelOption) = _ui.update { it.copy(chosen = o, needsToken = false, error = null) }

    fun setToken(t: String) { CompanionRuntime.setHfToken(getApplication(), t.trim().ifBlank { null }); _ui.update { it.copy(needsToken = false) } }

    fun download(o: ModelOption = _ui.value.chosen) {
        if (download?.isActive == true) return
        cancelDownload = false
        _ui.update { it.copy(phase = Phase.DOWNLOADING, progress = store.partialBytes(o) to -1L, error = null, needsToken = false) }
        download = viewModelScope.launch(Dispatchers.IO) {
            try {
                store.download(o, CompanionRuntime.hfToken(getApplication()), { done, total -> _ui.update { it.copy(progress = done to total) } }, { cancelDownload })
                _ui.update { it.copy(installed = it.installed + o.id) }
                start(o)
            } catch (e: NeedsTokenException) {
                _ui.update { it.copy(phase = Phase.SETUP, needsToken = true, progress = null) }
            } catch (e: Exception) {
                _ui.update { it.copy(phase = Phase.SETUP, progress = null, error = if (cancelDownload) null else "Download stopped: ${e.message}. Tap Download to resume.") }
            }
        }
    }

    fun cancelDownload() { cancelDownload = true }

    fun importModel(uri: Uri, o: ModelOption = _ui.value.chosen) {
        _ui.update { it.copy(phase = Phase.DOWNLOADING, progress = 0L to -1L, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                store.importFrom(uri, o) { done -> _ui.update { it.copy(progress = done to -1L) } }
                _ui.update { it.copy(installed = it.installed + o.id) }
                start(o)
            } catch (e: Exception) {
                _ui.update { it.copy(phase = Phase.SETUP, progress = null, error = "Couldn't import: ${e.message}") }
            }
        }
    }

    /** Loads the model and wakes the companion. */
    fun start(o: ModelOption) {
        val app = getApplication<Application>()
        CompanionRuntime.setSelectedModel(app, o)
        _ui.update { it.copy(phase = Phase.LOADING, error = null, progress = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                model?.close()
                val m = LiteRtModel(store.file(o).absolutePath, app.cacheDir.absolutePath, o.title, o.contextTokens)
                m.load()
                model = m
                val h = CompanionRuntime.host(app)
                companion = Companion(CompanionRuntime.workspace(app), m, Tools(h), h.catalog,
                    zone = { CompanionRuntime.zone(app, h) }, liveContext = { CompanionRuntime.contextLine(app, h) })
                _ui.update { it.copy(phase = Phase.READY, backend = m.backendInUse, name = companion?.ws?.name(), messages = readLog()) }
            } catch (e: Throwable) {
                _ui.update { it.copy(phase = Phase.SETUP, error = "Couldn't start the model: ${e.message}") }
            }
        }
    }

    fun send(text: String) {
        val c = companion ?: return
        if (text.isBlank() || _ui.value.busy) return
        _ui.update { it.copy(busy = true, streaming = "", activity = emptyList(), messages = it.messages + UiMsg("user", text.trim(), at = System.currentTimeMillis())) }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                synchronized(CompanionRuntime.lock) {
                    c.send(text) { e ->
                        when (e) {
                            is CompanionEvent.Text -> _ui.update { it.copy(streaming = it.streaming + e.delta) }
                            is CompanionEvent.ToolStarted -> _ui.update { it.copy(streaming = "", activity = it.activity + e.detail) }
                            is CompanionEvent.Note -> _ui.update { it.copy(activity = it.activity + e.text) }
                            else -> {}
                        }
                    }
                }
            } catch (e: Throwable) {
                _ui.update { it.copy(error = "Something went wrong: ${e.message}") }
            } finally {
                _ui.update { it.copy(busy = false, streaming = "", activity = emptyList(), messages = readLog(), name = c.ws.name()) }
            }
        }
    }

    fun stop() { companion?.cancel() }

    fun setCheckIns(on: Boolean) { CompanionRuntime.setCheckIns(getApplication(), on); _ui.update { it.copy(checkIns = on) } }

    fun refreshLog() = _ui.update { it.copy(messages = readLog()) }

    // ---------------------------------------------------------------- memory

    suspend fun memory(): MemoryView = withContext(Dispatchers.IO) {
        val ws = CompanionRuntime.workspace(getApplication())
        val taste = TasteBook(ws.dir).taste().likes
        MemoryView(ws.read("USER.md"), ws.read("MEMORY.md"), ws.read("SOUL.md"), ws.read("IDENTITY.md"),
            Subjects.ALL.associate { it.key to (taste[it.key] ?: 0.0) },
            ws.dailyNotes().reversed().take(60).map { it.nameWithoutExtension to it.readText() }, ws.read("DREAMS.md"))
    }

    fun saveFile(name: String, text: String) = viewModelScope.launch(Dispatchers.IO) {
        synchronized(CompanionRuntime.lock) { CompanionRuntime.workspace(getApplication()).write(name, text) }
        companion?.newSession()
    }

    fun setTaste(subject: String, weight: Double) = viewModelScope.launch(Dispatchers.IO) {
        TasteBook(CompanionRuntime.workspace(getApplication()).dir).set(subject, weight)
        companion?.newSession()
    }

    fun forgetEverything() = viewModelScope.launch(Dispatchers.IO) {
        synchronized(CompanionRuntime.lock) { CompanionRuntime.workspace(getApplication()).wipe() }
        val app = getApplication<Application>()
        CompanionRuntime.selectedModel(app)?.let { o -> if (store.installed(o)) start(o) }
        _ui.update { it.copy(messages = emptyList(), name = null) }
    }

    fun removeModel() {
        val o = _ui.value.chosen
        model?.close(); model = null; companion = null
        store.delete(o)
        CompanionRuntime.setSelectedModel(getApplication(), null)
        _ui.update { it.copy(phase = Phase.SETUP, installed = it.installed - o.id) }
    }

    override fun onCleared() {
        model?.close()
    }
}
