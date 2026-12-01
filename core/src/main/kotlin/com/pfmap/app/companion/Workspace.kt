package com.pfmap.app.companion

import com.pfmap.app.trip.Dates
import java.io.File

/**
 * The companion's home, laid out the way OpenClaw lays out an agent workspace (templates adapted from
 * OpenClaw, MIT License, Copyright (c) 2026 OpenClaw Foundation): plain Markdown the companion reads at
 * the start of every session and writes as it learns. Nothing is hidden state; the person can read and
 * edit every file from the app.
 *
 *   AGENTS.md     how the companion works (memory rules, tool habits)
 *   SOUL.md       persona, tone, boundaries
 *   IDENTITY.md   name, vibe, emoji (chosen in the first conversation)
 *   USER.md       who you are, as current directives ("Prefer…", "Never…")
 *   MEMORY.md     durable facts and decisions
 *   memory/YYYY-MM-DD.md   daily notes: what happened, where you slept, how it went
 *   memory/visits.jsonl    places you rated
 *   DREAMS.md     what the nightly consolidation changed
 *   taste.json    learned taste weights the planner uses
 *   BOOTSTRAP.md  the first-run ritual; deleted once the companion has a name
 */
class Workspace(val dir: File) {
    val memoryDir = File(dir, "memory")
    val sessionsDir = File(dir, "sessions")

    fun file(name: String) = File(dir, name)

    fun seed() {
        dir.mkdirs()
        for ((name, text) in Templates.ALL) {
            val f = file(name)
            if (!f.exists()) f.writeText(text)
        }
        if (!file("BOOTSTRAP.md").exists() && !configured()) file("BOOTSTRAP.md").writeText(Templates.BOOTSTRAP)
    }

    fun read(name: String): String = file(name).takeIf { it.isFile }?.readText().orEmpty()

    fun write(name: String, text: String) {
        val f = file(name)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(f)
    }

    /** True once the companion has been named (or the person edited the starter files). */
    fun configured(): Boolean =
        read("IDENTITY.md").let { it.isNotBlank() && it != Templates.IDENTITY } || read("USER.md").let { it.isNotBlank() && it != Templates.USER }

    val bootstrapPending: Boolean get() = file("BOOTSTRAP.md").isFile

    fun finishBootstrap() { file("BOOTSTRAP.md").delete() }

    /** The companion's chosen name, or null before the first conversation names it. */
    fun name(): String? = Regex("""(?m)^- Name:\s*(.+)$""").find(read("IDENTITY.md"))?.groupValues?.get(1)?.trim()
        ?.takeIf { it.isNotBlank() && !it.startsWith("(") }

    fun setIdentity(name: String, vibe: String, emoji: String) {
        write("IDENTITY.md", "# IDENTITY.md\n\n- Name: ${name.trim()}\n- Vibe: ${vibe.trim()}\n- Emoji: ${emoji.trim()}\n")
    }

    // ---------------------------------------------------------------- daily notes

    fun dailyName(date: String) = "memory/$date.md"

    fun appendDaily(date: String, time: String, text: String) {
        val f = file(dailyName(date))
        f.parentFile.mkdirs()
        if (!f.exists()) f.writeText("# ${Dates.short(date)} ($date)\n\n")
        f.appendText("- $time ${text.trim().replace("\n", " ")}\n")
    }

    fun dailyNotes(): List<File> = memoryDir.listFiles { f -> f.isFile && f.name.matches(Regex("""\d{4}-\d{2}-\d{2}.*\.md""")) }
        ?.sortedBy { it.name }.orEmpty()

    // ---------------------------------------------------------------- USER.md directives

    /** The directives under "## Directives". */
    fun directives(): List<String> = section(read("USER.md"), "## Directives").filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() }

    /**
     * Adds a directive, or replaces the one it supersedes: the line containing [replaces] if given,
     * else a directive about the same thing (same first three significant words).
     */
    fun upsertDirective(directive: String, replaces: String? = null): String {
        val d = directive.trim().removePrefix("- ").trim().replace("\n", " ")
        val text = read("USER.md").ifBlank { Templates.USER }
        val lines = text.lines().toMutableList()
        val start = lines.indexOfFirst { it.trim() == "## Directives" }.let { if (it < 0) { lines += listOf("", "## Directives"); lines.lastIndex } else it }
        var end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        // Drop the template's placeholder.
        for (i in end - 1 downTo start + 1) if (lines[i].trim() == "- Prefer ..." || lines[i].trim() == "- Prefer …") { lines.removeAt(i); end-- }
        val sig = signature(d)
        val target = (start + 1 until end).firstOrNull { i ->
            val l = lines[i]
            l.startsWith("- ") && ((replaces != null && replaces.isNotBlank() && l.contains(replaces, ignoreCase = true)) ||
                (sig.isNotEmpty() && signature(l.removePrefix("- ")) == sig))
        }
        val verb = if (target != null) { lines[target] = "- $d"; "Updated" } else {
            var at = end
            while (at - 1 > start && lines[at - 1].isBlank()) at--
            lines.add(at, "- $d"); "Added"
        }
        write("USER.md", lines.joinToString("\n").trimEnd() + "\n")
        return "$verb directive: $d"
    }

    // ---------------------------------------------------------------- MEMORY.md

    fun appendMemory(fact: String): String {
        val f = fact.trim().removePrefix("- ").replace("\n", " ")
        val text = read("MEMORY.md").ifBlank { Templates.MEMORY }
        if (text.lines().any { it.removePrefix("- ").trim().equals(f, ignoreCase = true) }) return "Already remembered: $f"
        write("MEMORY.md", text.trimEnd() + "\n- $f\n")
        return "Remembered: $f"
    }

    /** Removes lines mentioning [text] from USER.md and MEMORY.md; returns how many. */
    fun forget(text: String): Int {
        if (text.isBlank()) return 0
        var n = 0
        for (name in listOf("USER.md", "MEMORY.md")) {
            val lines = read(name).lines()
            val kept = lines.filterNot { it.startsWith("- ") && it.contains(text, ignoreCase = true) }
            n += lines.size - kept.size
            if (kept.size != lines.size) write(name, kept.joinToString("\n"))
        }
        return n
    }

    /** Everything memory search looks through. */
    fun searchable(): List<File> = listOf(file("USER.md"), file("MEMORY.md"), file("DREAMS.md")).filter { it.isFile } + dailyNotes()

    /** Erase all memory and start over (the person's choice, from settings). */
    fun wipe() {
        dir.deleteRecursively()
        seed()
    }

    companion object {
        private val STOP = setOf("prefer", "always", "never", "avoid", "the", "a", "an", "to", "of", "and", "or", "when", "in", "on", "for", "with", "my", "their", "them", "they", "i", "you", "is", "be", "do", "not", "don't")

        fun signature(s: String): String = s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(' ')
            .filter { it.length > 2 && it !in STOP }.take(3).joinToString(" ")

        fun section(text: String, heading: String): List<String> {
            val lines = text.lines()
            val i = lines.indexOfFirst { it.trim() == heading }
            if (i < 0) return emptyList()
            return lines.drop(i + 1).takeWhile { !it.startsWith("## ") }.map { it.trim() }.filter { it.isNotEmpty() }
        }
    }
}
