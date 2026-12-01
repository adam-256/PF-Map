package com.pfmap.app.companion

import com.pfmap.app.tools.ToolResult
import com.pfmap.app.tools.Tools
import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.TripJson
import com.pfmap.app.wander.Clock
import com.pfmap.app.wander.PlaceCatalog
import com.pfmap.app.wander.Subjects
import com.pfmap.app.wander.Taste
import com.pfmap.app.wander.Weekdays
import com.pfmap.app.wander.Zones
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

sealed interface CompanionEvent {
    data class Text(val delta: String) : CompanionEvent
    data class ToolStarted(val name: String, val detail: String) : CompanionEvent
    data class ToolFinished(val name: String, val detail: String, val isError: Boolean) : CompanionEvent
    data class Reply(val message: ChatMessage) : CompanionEvent
    data class Note(val text: String) : CompanionEvent
}

/**
 * The travel companion: a persistent agent modelled on OpenClaw. Each session starts from its
 * workspace files (soul, identity, what it knows about you, long-term memory, recent days); it acts
 * through the same trip tools external agents use plus memory tools; before old turns are summarised
 * it silently saves what matters; overnight it consolidates daily notes into long-term memory.
 */
class Companion(
    val ws: Workspace,
    private val model: ChatModel,
    private val tripTools: Tools?,
    private val catalog: PlaceCatalog? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> String = { "America/New_York" },
    /** One line about right now: where they are, today's plan. Prepended to each message they send. */
    private val liveContext: () -> String = { "" },
) {
    val taste = TasteBook(ws.dir)
    private val historyFile = File(ws.sessionsDir, "main.jsonl")
    private val logFile = File(ws.sessionsDir, "log.jsonl")
    private val summaryFile = File(ws.sessionsDir, "summary.md")
    private val history = ArrayList<ChatMessage>()
    private var system: String = ""
    @Volatile private var cancelled = false

    init {
        ws.seed()
        ws.sessionsDir.mkdirs()
        history += readJsonl(historyFile)
    }

    /** Everything said so far that a person would see (survives compaction). */
    fun log(): List<ChatMessage> = readJsonl(logFile)

    fun cancel() { cancelled = true; model.cancel() }

    // ---------------------------------------------------------------- the prompt

    private fun localNow(): Pair<String, Int> {
        val ms = now()
        val off = Zones.offsetMinutes(zone(), ms)
        val local = ms + off * 60_000L
        return Dates.fromEpochMillis(local) to (Math.floorMod(local, 86_400_000L) / 60_000L).toInt()
    }

    private fun clip(s: String, max: Int, fromEnd: Boolean = false): String =
        if (s.length <= max) s else if (fromEnd) "…" + s.takeLast(max) else s.take(max) + "…"

    /** Built at the start of a session and after compaction; stable in between so a local model can keep its cache. */
    fun buildSystem(): String {
        val compact = model.compact
        val (date, _) = localNow()
        val name = ws.name()
        val recent = ws.dailyNotes().takeLast(2).joinToString("\n") { it.readText() }
        return buildString {
            append("You are ${name ?: "a new travel companion who hasn't been named yet"}, living in the Cloud Wandering app on their phone.\n\n")
            append(ws.read("SOUL.md").trim()).append("\n\n")
            append(ws.read("IDENTITY.md").trim()).append("\n\n")
            append(ws.read("AGENTS.md").trim()).append("\n\n")
            append("## About them (USER.md)\n").append(clip(Workspace.section(ws.read("USER.md"), "## Directives").joinToString("\n").ifBlank { "(nothing yet)" }, 4000)).append("\n\n")
            append("## Long-term memory (MEMORY.md)\n").append(clip(ws.read("MEMORY.md").lines().filter { it.startsWith("- ") }.joinToString("\n").ifBlank { "(nothing yet)" }, if (compact) 3000 else 12000, fromEnd = true)).append("\n\n")
            if (recent.isNotBlank()) append("## Recent days (daily notes)\n").append(clip(recent, if (compact) 1500 else 6000, fromEnd = true)).append("\n\n")
            append("## Their taste\n").append(taste.describe()).append("\n\n")
            readSummary()?.let { append("## Earlier in this conversation\n").append(it).append("\n\n") }
            if (ws.bootstrapPending) append("## First conversation\n").append(ws.read("BOOTSTRAP.md").trim()).append("\n\n")
            append("Today is ${Weekdays.long(date)}, ${Dates.short(date)} ($date). Their messages begin with a [context] line: the time, where they are, today's plan.")
        }
    }

    private fun readSummary(): String? = summaryFile.takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }

    private fun ensureSession() { if (system.isEmpty()) system = buildSystem() }

    /** Start fresh: memory is re-read; the conversation so far stays in the log and the summary. */
    fun newSession() { system = buildSystem() }

    // ---------------------------------------------------------------- tools

    private val tripProfile = setOf("explore", "find_places", "find_camps", "find_gyms", "sun_times", "weather", "compose_trip", "get_trip", "geocode", "drive_time", "subjects")

    private fun spec(name: String, desc: String, required: List<String>, vararg props: Pair<String, JsonObject>) = ToolSpec(name, desc, buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(props.toMap()))
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
    })
    private fun p(type: String, desc: String, enum: List<String>? = null) = buildJsonObject {
        put("type", type); put("description", desc)
        if (enum != null) put("enum", JsonArray(enum.map { JsonPrimitive(it) }))
    }

    private val memoryTools = listOf(
        spec("memory_search", "Search your memory (USER.md, MEMORY.md, daily notes) for something you may already know.", listOf("query"),
            "query" to p("string", "What to look for"), "limit" to p("integer", "Most results (default 6)")),
        spec("memory_get", "Read a memory file, e.g. memory/2026-12-07.md or MEMORY.md.", listOf("file"),
            "file" to p("string", "Path inside your workspace"), "from" to p("integer", "First line (default 1)"), "lines" to p("integer", "How many lines (default 60)")),
        spec("remember", "Save something. scope=user: a stable preference or fact about them, written as a directive (\"Prefer…\", \"Never…\", \"Drives a…\"); it replaces an older directive on the same thing. scope=long_term: a durable fact or decision. scope=today: what happened today.",
            listOf("fact", "scope"), "fact" to p("string", "What to remember, one line"), "scope" to p("string", "Where it belongs", listOf("user", "long_term", "today")),
            "replaces" to p("string", "Text of an older directive this replaces")),
        spec("forget", "Remove saved lines that mention this text (from USER.md and MEMORY.md).", listOf("text"), "text" to p("string", "Text to remove")),
        spec("rate_place", "Record how they liked a place (1 = never again, 5 = loved it). Teaches the planner their taste.", listOf("name", "rating"),
            "name" to p("string", "Place name"), "rating" to p("integer", "1 to 5"), "placeId" to p("string", "Id from find_places if known"),
            "note" to p("string", "What they said about it")),
        spec("set_taste", "Set how much they like a kind of place, -1 (avoid) to 1 (love). Subjects: ${Subjects.BY_KEY.keys.joinToString()}.", listOf("subject", "weight"),
            "subject" to p("string", "Subject key", Subjects.BY_KEY.keys.toList()), "weight" to p("number", "-1 to 1")),
        spec("set_identity", "Save the name, vibe and emoji they chose for you.", listOf("name"),
            "name" to p("string", "Your name"), "vibe" to p("string", "One line about who you are"), "emoji" to p("string", "One emoji")),
    )

    /** Tools the model sees: memory tools first, then the trip tools that fit its context. */
    fun toolSpecs(memoryOnly: Boolean = false): List<ToolSpec> {
        if (memoryOnly || tripTools == null) return memoryTools
        val trip = tripTools.all.filter { !model.compact || it.name in tripProfile }.map { ToolSpec(it.name, it.description, it.inputSchema) }
        return memoryTools + trip
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.num(k: String) = this[k]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull ?: this[k]?.jsonPrimitive?.doubleOrNull?.toInt()

    private fun tasteJson(t: Taste) = TripJson.encodeToJsonElement(Taste.serializer(), t).jsonObject

    /** Adds the learned taste (and places they disliked) to planning calls that didn't specify their own. */
    private fun personalize(name: String, args: JsonObject): JsonObject {
        val t = taste.taste()
        return when (name) {
            "find_places", "explore" -> if (args["taste"] == null) JsonObject(args + ("taste" to tasteJson(t))) else args
            "compose_trip" -> {
                val intent = args["intent"] as? JsonObject ?: return args
                var i = intent
                if (i["taste"] == null) i = JsonObject(i + ("taste" to tasteJson(t)))
                val dislikes = taste.disliked()
                if (dislikes.isNotEmpty()) {
                    val avoid = ((i["avoid"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty() + dislikes).distinct()
                    i = JsonObject(i + ("avoid" to JsonArray(avoid.map { JsonPrimitive(it) })))
                }
                JsonObject(args + ("intent" to i))
            }
            else -> args
        }
    }

    fun execute(call: ToolCallRec): ToolResult {
        val a = call.arguments
        val (date, minute) = localNow()
        fun ok(s: String) = ToolResult(s)
        fun err(s: String) = ToolResult(s, isError = true)
        return try {
            when (call.name) {
                "memory_search" -> {
                    val hits = MemoryIndex(ws.dir, ws.searchable()).search(a.str("query").orEmpty(), (a.int("limit") ?: 6).coerceIn(1, 20))
                    ok(if (hits.isEmpty()) "Nothing in memory about that." else hits.joinToString("\n") { "${it.file}:${it.line} ${it.text}" })
                }
                "memory_get" -> {
                    val path = a.str("file").orEmpty().trimStart('/')
                    val f = File(ws.dir, path).canonicalFile
                    if (!f.path.startsWith(ws.dir.canonicalPath) || !f.isFile) err("No such memory file: $path")
                    else {
                        val from = (a.int("from") ?: 1).coerceAtLeast(1)
                        val lines = f.readLines().drop(from - 1).take((a.int("lines") ?: 60).coerceIn(1, 400))
                        ok(lines.joinToString("\n").ifBlank { "(empty)" })
                    }
                }
                "remember" -> {
                    val fact = a.str("fact")?.trim().orEmpty().ifBlank { return err("Nothing to remember.") }
                    when (a.str("scope")) {
                        "user" -> ok(ws.upsertDirective(fact, a.str("replaces")))
                        "today" -> { ws.appendDaily(date, Clock.fmt(minute), fact); ok("Noted for today.") }
                        else -> ok(ws.appendMemory(fact))
                    }
                }
                "forget" -> ok("Removed ${ws.forget(a.str("text").orEmpty())} line(s).")
                "rate_place" -> {
                    val name = a.str("name").orEmpty().ifBlank { return err("Which place?") }
                    val rating = a.int("rating") ?: return err("Rating 1–5 needed.")
                    val place = catalog?.let { c -> runCatching { c.named(name, null, 5000.0) }.getOrNull()?.firstOrNull { it.id == a.str("placeId") } ?: runCatching { c.named(name, null, 5000.0) }.getOrNull()?.firstOrNull() }
                    val changes = taste.rate(date, place?.name ?: name, rating, TasteBook.subjectsOf(place), place?.id ?: a.str("placeId").orEmpty(), a.str("note").orEmpty())
                    ws.appendDaily(date, Clock.fmt(minute), "Rated ${place?.name ?: name} $rating/5" + (a.str("note")?.let { ": $it" } ?: ""))
                    ok("Saved $rating/5 for ${place?.name ?: name}." + if (changes.isEmpty()) "" else " Taste: " +
                        changes.entries.joinToString { (k, v) -> "$k ${"%.2f".format(v.first)}→${"%.2f".format(v.second)}" })
                }
                "set_taste" -> {
                    val t = taste.set(a.str("subject").orEmpty(), a.num("weight") ?: return err("weight needed"))
                    ok("Taste now: " + t.likes.entries.joinToString { "${it.key} ${"%.2f".format(it.value)}" })
                }
                "set_identity" -> {
                    val name = a.str("name")?.trim().orEmpty().ifBlank { return err("A name is needed.") }
                    ws.setIdentity(name, a.str("vibe").orEmpty(), a.str("emoji").orEmpty())
                    ws.finishBootstrap()
                    ok("Identity saved: $name.")
                }
                else -> {
                    val tools = tripTools ?: return err("Trip tools aren't available here.")
                    tools.call(call.name, personalize(call.name, a))
                }
            }
        } catch (e: IllegalArgumentException) {
            err(e.message ?: "Bad arguments")
        }
    }

    // ---------------------------------------------------------------- the loop

    private fun contextLine(): String {
        val (date, minute) = localNow()
        val extra = liveContext().trim()
        return "[${Weekdays.long(date).take(3)} ${Dates.short(date)}, ${Clock.fmt(minute)}" + (if (extra.isNotBlank()) " · $extra" else "") + "]"
    }

    private fun resultCap() = if (model.compact) 1800 else 8000

    private fun runTools(turn: ModelTurn, into: MutableList<ChatMessage>, onEvent: (CompanionEvent) -> Unit) {
        into += ChatMessage("assistant", turn.text.trim(), toolCalls = turn.toolCalls, at = now())
        for (call in turn.toolCalls) {
            onEvent(CompanionEvent.ToolStarted(call.name, describeCall(call)))
            val r = execute(call)
            val text = clip(r.text, resultCap())
            into += ChatMessage("tool", text, toolCallId = call.id, toolName = call.name, at = now())
            onEvent(CompanionEvent.ToolFinished(call.name, text.lineSequence().firstOrNull().orEmpty().take(140), r.isError))
        }
    }

    private fun describeCall(c: ToolCallRec): String = when (c.name) {
        "memory_search" -> "Searching memory for “${c.arguments.str("query")}”"
        "remember" -> "Remembering: ${c.arguments.str("fact")}"
        "rate_place" -> "Saving ${c.arguments.str("rating")}/5 for ${c.arguments.str("name")}"
        "find_places" -> "Looking for places" + (c.arguments.str("name")?.let { " named $it" } ?: "")
        "compose_trip" -> "Planning the trip"
        "find_camps" -> "Finding camps"
        "find_gyms" -> "Finding Planet Fitness clubs"
        "weather" -> "Checking the forecast"
        "sun_times" -> "Checking the light"
        "explore" -> "Exploring regions"
        else -> c.name.replace('_', ' ')
    }

    /** One exchange: their message in, the companion's reply out (with any tool calls in between). */
    fun send(text: String, onEvent: (CompanionEvent) -> Unit = {}): ChatMessage {
        cancelled = false
        ensureSession()
        val user = ChatMessage("user", text.trim(), context = contextLine(), at = now())
        history += user
        appendLog(user)
        for (round in 0 until MAX_ROUNDS) {
            if (cancelled) break
            maybeCompact(onEvent)
            val turn = model.complete(system, history, toolSpecs(), { onEvent(CompanionEvent.Text(it)) })
            if (turn.toolCalls.isEmpty()) {
                val reply = ChatMessage("assistant", turn.text.trim(), at = now())
                history += reply
                persist()
                appendLog(reply)
                onEvent(CompanionEvent.Reply(reply))
                return reply
            }
            runTools(turn, history, onEvent)
            persist()
        }
        val reply = ChatMessage("assistant", if (cancelled) "(stopped)" else "I kept going in circles on that one. Could you put it another way?", at = now())
        history += reply
        persist()
        appendLog(reply)
        onEvent(CompanionEvent.Reply(reply))
        return reply
    }

    /** A message the companion starts (a morning brief, an evening check-in). */
    fun addProactive(text: String): ChatMessage {
        val m = ChatMessage("assistant", text, proactive = true, at = now())
        // The model needs a user turn before an assistant one; give it a neutral marker.
        history += ChatMessage("user", "(check-in)", context = contextLine(), at = now())
        history += m
        persist()
        appendLog(m)
        val (date, minute) = localNow()
        ws.appendDaily(date, Clock.fmt(minute), "Check-in: ${text.lineSequence().first().take(160)}")
        return m
    }

    // ---------------------------------------------------------------- compaction, flush, dreaming

    fun estimateTokens(msgs: List<ChatMessage> = history): Int =
        ((system.length + msgs.sumOf { it.text.length + it.context.length + it.toolCalls.sumOf { c -> c.arguments.toString().length + c.name.length } } +
            toolSpecs().sumOf { it.description.length + it.inputSchema.toString().length }) / 3.6).toInt()

    private fun maybeCompact(onEvent: (CompanionEvent) -> Unit) {
        if (history.size < 8 || estimateTokens() < model.contextTokens * 0.7) return
        compact(onEvent)
    }

    /**
     * OpenClaw's order: first a silent memory flush (save anything durable), then summarise the older
     * part of the conversation, keep the recent tail, and start a fresh session prompt that includes
     * the summary and the newly saved memories.
     */
    fun compact(onEvent: (CompanionEvent) -> Unit = {}) {
        onEvent(CompanionEvent.Note("Tidying up my memory…"))
        val flush = ArrayList(history)
        flush += ChatMessage("user", "[Memory flush] Older messages are about to be summarised. Save anything durable with remember " +
            "(user for preferences, long_term for facts, today for what happened). Don't repeat what's already saved. Reply DONE when finished.", at = now())
        for (i in 0 until 3) {
            val turn = runCatching { model.complete(system, flush, toolSpecs(memoryOnly = true), {}) }.getOrNull() ?: break
            if (turn.toolCalls.isEmpty()) break
            runTools(turn, flush, {})
        }
        // Keep the last few exchanges, starting at a message from them.
        var cut = (history.size - 6).coerceAtLeast(0)
        while (cut > 0 && history[cut].role != "user") cut--
        val old = history.subList(0, cut).toList()
        if (old.isNotEmpty()) {
            val ask = old + ChatMessage("user", "Summarise the conversation so far for your future self in under 120 words: decisions, plans, " +
                "what they asked for, open questions. Plain sentences, no greeting.", at = now())
            val summary = runCatching { model.complete(system, ask, emptyList(), {}).text.trim() }.getOrDefault("")
            val previous = readSummary()
            summaryFile.writeText(listOfNotNull(previous?.let { clip(it, 600, fromEnd = true) }, summary.ifBlank { null }).joinToString("\n"))
            val tail = history.subList(cut, history.size).toList()
            history.clear(); history += tail
        }
        system = buildSystem()
        persist()
    }

    /**
     * The nightly consolidation ("dreaming"): read the last week of daily notes and ratings, promote what's
     * durable into USER.md / MEMORY.md / taste, and write what changed to DREAMS.md. Runs on its own
     * scratch conversation, never in the visible chat.
     */
    fun dream(onEvent: (CompanionEvent) -> Unit = {}): String {
        val notes = ws.dailyNotes().takeLast(7).joinToString("\n") { it.readText() }
        if (notes.isBlank()) return "Nothing new to consolidate."
        val (date, _) = localNow()
        val visits = taste.visits().takeLast(20).joinToString("\n") { "${it.date} ${it.name}: ${it.rating}/5 ${it.note}" }
        val scratch = arrayListOf(ChatMessage("user", "[Nightly review] Your recent daily notes:\n${clip(notes, if (model.compact) 5000 else 20000, fromEnd = true)}\n\n" +
            "Ratings:\n${visits.ifBlank { "(none)" }}\n\nPromote what's durable: remember(scope=user) for stable preferences about them, " +
            "remember(scope=long_term) for facts and decisions, set_taste only when ratings clearly point one way. Skip what's already in " +
            "your memory. Then reply with one or two plain lines saying what you changed (or that nothing needed changing).", at = now()))
        val sys = buildSystem()
        var reply = ""
        for (i in 0 until MAX_ROUNDS) {
            val turn = model.complete(sys, scratch, toolSpecs(memoryOnly = true), {})
            if (turn.toolCalls.isEmpty()) { reply = turn.text.trim(); break }
            runTools(turn, scratch, onEvent)
        }
        val f = ws.file("DREAMS.md")
        if (!f.exists()) f.writeText(Templates.DREAMS)
        f.appendText("## $date\n${reply.ifBlank { "(no summary)" }}\n\n")
        system = ""
        return reply
    }

    // ---------------------------------------------------------------- persistence

    private fun persist() {
        historyFile.parentFile.mkdirs()
        val tmp = File(historyFile.parentFile, historyFile.name + ".tmp")
        tmp.writeText(history.joinToString("") { TripJson.encodeToString(ChatMessage.serializer(), it) + "\n" })
        tmp.renameTo(historyFile)
    }

    private fun appendLog(m: ChatMessage) {
        logFile.parentFile.mkdirs()
        logFile.appendText(TripJson.encodeToString(ChatMessage.serializer(), m) + "\n")
    }

    /** The current in-context history (for tests and debugging). */
    fun history(): List<ChatMessage> = history.toList()

    companion object {
        const val MAX_ROUNDS = 6

        fun readJsonl(f: File): List<ChatMessage> = runCatching { f.readLines() }.getOrDefault(emptyList())
            .mapNotNull { runCatching { TripJson.decodeFromString(ChatMessage.serializer(), it) }.getOrNull() }
    }
}
