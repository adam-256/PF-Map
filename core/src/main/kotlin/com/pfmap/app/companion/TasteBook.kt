package com.pfmap.app.companion

import com.pfmap.app.trip.TripJson
import com.pfmap.app.wander.Place
import com.pfmap.app.wander.Subjects
import com.pfmap.app.wander.Taste
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.math.roundToInt

@Serializable
data class Visit(val date: String, val name: String, val placeId: String = "", val rating: Int, val subjects: Map<String, Double> = emptyMap(), val note: String = "")

/**
 * The taste the planner uses, learned over time. Ratings nudge the weights of the subjects a place
 * belongs to (a 5 for a mossy rock city raises rocks and moss; a 1 for a plain overlook lowers vistas),
 * so the companion's suggestions drift toward what they actually enjoy.
 */
class TasteBook(private val dir: File) {
    private val file = File(dir, "taste.json")
    private val visitsFile = File(dir, "memory/visits.jsonl")

    fun taste(): Taste = runCatching { TripJson.decodeFromString(Taste.serializer(), file.readText()) }.getOrNull() ?: Taste()

    fun save(t: Taste) {
        dir.mkdirs()
        file.writeText(TripJson.encodeToString(Taste.serializer(), t))
    }

    fun set(subject: String, weight: Double): Taste {
        require(subject in Subjects.BY_KEY) { "Unknown subject '$subject'. Subjects: ${Subjects.BY_KEY.keys.joinToString()}" }
        val t = taste()
        return t.copy(likes = t.likes + (subject to weight.coerceIn(-1.0, 1.0))).also { save(it) }
    }

    /**
     * Learn from a rating of 1..5. Each subject the place belongs to (with confidence c) moves by
     * 0.15 × c × (rating − 3) / 2: a 5 adds up to 0.15, a 1 takes away up to 0.15, a 3 changes nothing.
     */
    fun rate(date: String, name: String, rating: Int, subjects: Map<String, Double>, placeId: String = "", note: String = ""): Map<String, Pair<Double, Double>> {
        val r = rating.coerceIn(1, 5)
        val t = taste()
        val likes = t.likes.toMutableMap()
        val changes = LinkedHashMap<String, Pair<Double, Double>>()
        for ((k, c) in subjects) {
            if (k !in Subjects.BY_KEY || c < 0.3) continue
            val before = likes[k] ?: 0.0
            val after = (before + 0.15 * c * (r - 3) / 2.0).coerceIn(-1.0, 1.0)
            if (after != before) { likes[k] = Math.round(after * 100) / 100.0; changes[k] = before to likes[k]!! }
        }
        save(t.copy(likes = likes))
        visitsFile.parentFile.mkdirs()
        visitsFile.appendText(TripJson.encodeToString(Visit.serializer(), Visit(date, name, placeId, r, subjects, note)) + "\n")
        return changes
    }

    fun visits(): List<Visit> = runCatching { visitsFile.readLines() }.getOrDefault(emptyList())
        .mapNotNull { runCatching { TripJson.decodeFromString(Visit.serializer(), it) }.getOrNull() }

    /** Places rated 1–2: the planner leaves them out. */
    fun disliked(): List<String> = visits().filter { it.rating <= 2 }.map { it.placeId.ifBlank { it.name } }.distinct()

    fun describe(): String {
        val t = taste()
        val likes = t.likes.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${"%.2f".format(it.value)}" }
        val v = visits()
        val loved = v.filter { it.rating >= 5 }.map { it.name }.distinct().takeLast(6)
        return buildString {
            append("Taste weights (−1 avoid … 1 love): $likes; hidden gems ${(t.gems * 100).roundToInt()}%")
            if (t.lowEffort) append("; prefers payoff along the way over hiking for exercise")
            if (loved.isNotEmpty()) append(". Loved: ${loved.joinToString()}")
            val nope = v.filter { it.rating <= 2 }.map { it.name }.distinct().takeLast(6)
            if (nope.isNotEmpty()) append(". Didn't enjoy: ${nope.joinToString()}")
            append('.')
        }
    }

    companion object {
        fun subjectsOf(p: Place?): Map<String, Double> = p?.subjects.orEmpty()
    }
}
