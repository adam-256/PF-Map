package com.pfmap.app.companion

import java.io.File
import kotlin.math.ln

/** A hit from memory search: where it is and what it says. */
data class MemoryHit(val file: String, val line: Int, val text: String, val score: Double)

/**
 * Keyword search over the memory files (BM25 over small chunks), like OpenClaw's built-in
 * memory_search without the vector half: fast, offline, and good at names of places and people.
 * Newer daily notes get a small boost.
 */
class MemoryIndex(private val root: File, files: List<File>) {
    private data class Chunk(val file: String, val line: Int, val text: String, val terms: Map<String, Int>, val len: Int, val boost: Double)

    private val chunks = ArrayList<Chunk>()
    private val df = HashMap<String, Int>()
    private val avgLen: Double

    init {
        val dailies = files.filter { it.name.matches(Regex("""\d{4}-\d{2}-\d{2}.*\.md""")) }.sortedBy { it.name }
        for (f in files) {
            val rel = f.relativeTo(root).path
            val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
            val rank = dailies.indexOf(f)
            val boost = if (rank < 0) 1.1 else 1.0 + 0.15 * (rank + 1).toDouble() / dailies.size
            var start = 0
            while (start < lines.size) {
                // A chunk is a bullet (with its wrapped lines) or a paragraph, at most 6 lines.
                var end = start + 1
                while (end < lines.size && end - start < 6 && lines[end].isNotBlank() && !lines[end].startsWith("- ") && !lines[end].startsWith("#")) end++
                val text = lines.subList(start, end).joinToString(" ").trim()
                if (text.isNotEmpty() && !text.startsWith("#")) {
                    val terms = tokenize(text).groupingBy { it }.eachCount()
                    if (terms.isNotEmpty()) {
                        chunks += Chunk(rel, start + 1, text, terms, terms.values.sum(), boost)
                        terms.keys.forEach { df[it] = (df[it] ?: 0) + 1 }
                    }
                }
                start = end
            }
        }
        avgLen = chunks.map { it.len }.average().takeIf { !it.isNaN() } ?: 1.0
    }

    fun search(query: String, limit: Int = 6): List<MemoryHit> {
        val q = tokenize(query).distinct()
        if (q.isEmpty() || chunks.isEmpty()) return emptyList()
        val n = chunks.size.toDouble()
        val k1 = 1.2; val b = 0.75
        return chunks.mapNotNull { c ->
            var s = 0.0
            for (t in q) {
                val tf = c.terms[t] ?: continue
                val idf = ln(1 + (n - (df[t] ?: 0) + 0.5) / ((df[t] ?: 0) + 0.5))
                s += idf * tf * (k1 + 1) / (tf + k1 * (1 - b + b * c.len / avgLen))
            }
            if (s > 0) MemoryHit(c.file, c.line, c.text, s * c.boost) else null
        }.sortedByDescending { it.score }.take(limit)
    }

    companion object {
        private val STOP = setOf("the", "a", "an", "and", "or", "of", "to", "in", "on", "at", "for", "with", "is", "it", "was", "be", "i", "my", "me",
            "you", "your", "we", "they", "them", "that", "this", "what", "how", "did", "do", "about", "from", "as", "are", "were", "had", "has")

        fun tokenize(s: String): List<String> = s.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).map { it.trim('\'') }
            .filter { it.length > 1 && it !in STOP }.map { stem(it) }

        /** Just enough stemming to match "rocks"/"rock", "camped"/"camp". */
        private fun stem(w: String): String = when {
            w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
            w.length > 4 && w.endsWith("ed") -> w.dropLast(2)
            w.length > 3 && w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }
    }
}
