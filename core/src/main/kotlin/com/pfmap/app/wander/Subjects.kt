package com.pfmap.app.wander

import kotlinx.serialization.Serializable

/**
 * What a place is worth going to see, as a photographer thinks of it. Agents translate a person's
 * taste ("the rockiest places", "fungi and lichen for macro") into weights over these keys.
 */
@Serializable
data class SubjectDef(
    val key: String,
    val label: String,
    val blurb: String,
    /** Typical minutes on foot at the place, walking and photographing. */
    val dwellMin: Int,
    /** short (under ~1 mi), moderate (1-3 mi), long (a real hike). */
    val walk: String,
)

object Subjects {
    val ALL: List<SubjectDef> = listOf(
        SubjectDef("rocks", "Rock formations", "Rock cities, boulder fields, outcrops, cliffs, ledges", 75, "short"),
        SubjectDef("summit", "Rocky summits", "Open, rocky summits and ledges with views; usually a climb", 150, "long"),
        SubjectDef("quarry", "Old quarries", "Abandoned quarries and quarry preserves: cut granite, pools, spoil piles", 60, "short"),
        SubjectDef("gorge", "Gorges & glens", "Gorges, glens, ravines, canyons, notches", 90, "moderate"),
        SubjectDef("waterfall", "Waterfalls", "Waterfalls and cascades", 45, "short"),
        SubjectDef("moss", "Moss, lichen & fungi", "Old-growth and hemlock ravines, natural areas, damp shady forest: macro country", 90, "short"),
        SubjectDef("fields", "Fields & meadows", "Meadows, grasslands, barrens, balds: open walking", 60, "short"),
        SubjectDef("vista", "Viewpoints", "Overlooks and vistas, mostly by the road", 20, "short"),
        SubjectDef("wetland", "Bogs & marshes", "Bogs, fens and marshes, often with boardwalks", 45, "short"),
        SubjectDef("caves", "Caves & rock shelters", "Caves, rock shelters, overhangs", 45, "short"),
        SubjectDef("history", "Bridges & ruins", "Covered bridges, iron furnaces, ruins, old mills", 25, "short"),
    )
    val BY_KEY: Map<String, SubjectDef> = ALL.associateBy { it.key }

    private fun rx(s: String) = Regex(s, RegexOption.IGNORE_CASE)
    private val ROCK_NAME = rx("""\b(rocks?|boulders?|ledges?|crags?|rock city|pinnacles?|outcrops?|bluffs?|cliffs?|palisades?|tors?|chimneys?|balanced rock|rock garden)\b""")
    private val SUMMIT_NAME = rx("""\b(rocks?|ledges?|knob|bald|pinnacle|crag|lookout|cliffs?|dome|baldface|notch)\b""")
    private val GORGE_NAME = rx("""\b(gorge|glen|ravine|canyon|gulf|chasm|gulch|notch|flume|narrows)\b""")
    private val FALLS_NAME = rx("""\b(falls|cascades?|cataract|waterfalls?)\b""")
    private val MOSS_NAME = rx("""\b(old[ -]?growth|hemlocks?|natural area|wild area|cathedral|ferns?|moss|virgin|primeval|cove|hollow|ravine|glen|bog)\b""")
    // "Field" alone is usually a ballfield or an airfield; real meadows are tagged as grassland or meadow.
    private val FIELD_NAME = rx("""\b(meadows?|prairie|barrens|savanna|bald|grasslands?|pastures?|heath)\b""")
    private val VISTA_NAME = rx("""\b(vista|overlook|lookout|scenic view|viewpoint|outlook)\b""")
    private val WET_NAME = rx("""\b(bog|marsh|fen|swamp|boardwalk|wetlands?)\b""")
    private val CAVE_NAME = rx("""\b(caves?|cavern|rock shelter|overhang|grotto)\b""")
    private val QUARRY_NAME = rx("""\bquarr(y|ies)\b""")
    private val QUARRY_OK = rx("""\b(preserve|park|historic|old|abandoned|museum|trail|reserve|conservation|town forest)\b""")
    private val COVERED = rx("""\bcovered bridge\b""")
    /** Town parks named for a street, a fire company or ball fields: not what a wanderer means by a park. */
    private val NOT_NATURE = rx("""\b(fire ?(men|man)'?s?|fireman's|firemens|recreation(al)? (park|area|complex)|playground|ball ?fields?|ballpark|stadium|field|athletic|little league|sports? (complex|park)|community park|township park|borough park|memorial park|dog park|skate ?park|swimming pool|pool|golf|tot lot)\b|\b(ave|avenue|street|st|road|rd|drive|dr|blvd|lane)\.? park\b""")

    /**
     * How strongly a mapped place belongs to each subject (0..1), from its OpenStreetMap tags and name.
     * Empty when it's nothing a wanderer would stop for, or when it's off limits (private, active quarry).
     */
    fun classify(tags: Map<String, String>): Map<String, Double> {
        val name = tags["name"].orEmpty()
        if (name.isBlank()) return emptyMap()
        val access = tags["access"].orEmpty()
        if (access == "private" || access == "no") return emptyMap()
        val nat = tags["natural"].orEmpty()
        val out = HashMap<String, Double>()
        fun put(k: String, v: Double) { if (v > (out[k] ?: 0.0)) out[k] = v }
        val area = tags["leisure"] in setOf("nature_reserve", "park") || tags["boundary"] in setOf("protected_area", "national_park") ||
            tags["tourism"] == "attraction"
        // A town park is only a place when its tags say nature, not when its name happens to say "glen" or "hemlock".
        if (tags["leisure"] == "park" && nat.isBlank() && NOT_NATURE.containsMatchIn(name)) return emptyMap()

        when (nat) {
            "bare_rock", "rock", "stone", "arch", "blockfield", "boulder" -> put("rocks", 1.0)
            "cliff" -> put("rocks", 0.9)
            "scree" -> put("rocks", 0.6)
            "rock_shelter" -> { put("caves", 0.9); put("rocks", 0.6) }
            "cave_entrance" -> put("caves", 1.0)
            "gorge" -> put("gorge", 1.0)
            "valley" -> if (GORGE_NAME.containsMatchIn(name)) put("gorge", 1.0)
            "waterfall" -> put("waterfall", 1.0)
            "peak" -> put("summit", if (SUMMIT_NAME.containsMatchIn(name)) 0.9 else if (tags.containsKey("wikidata")) 0.55 else 0.25)
            "grassland", "heath", "meadow" -> put("fields", 0.9)
            "wetland" -> {
                put("wetland", 0.85)
                if (tags["wetland"] in setOf("bog", "fen", "swamp")) put("moss", 0.6)
            }
        }
        if (tags["geological"]?.isNotBlank() == true) put("rocks", 0.8)
        if (tags["waterway"] == "waterfall") put("waterfall", 1.0)
        if (tags["tourism"] == "viewpoint") put("vista", 1.0)
        if (tags["landuse"] == "meadow") put("fields", 0.7)
        if (tags["old_growth"] == "yes") put("moss", 1.0)

        // Quarries only when they're a preserve, park or historic site; working quarries are dangerous and private.
        val quarryish = tags["landuse"] == "quarry" || tags["historic"] == "quarry" || QUARRY_NAME.containsMatchIn(name)
        if (quarryish && (tags["historic"] == "quarry" || area || QUARRY_OK.containsMatchIn(name))) put("quarry", 1.0)
        if (tags["landuse"] == "quarry" && !out.containsKey("quarry")) return emptyMap()

        if ((tags["covered"] == "yes" && tags.containsKey("bridge")) || COVERED.containsMatchIn(name)) put("history", 1.0)
        if (tags["historic"] in setOf("ruins", "furnace", "mine", "charcoal_pile", "mill", "lime_kiln", "kiln", "aqueduct")) put("history", 0.7)

        // Names carry most of the meaning for parks and preserves ("Ricketts Glen", "Bilger's Rocks").
        val named = area || nat.isNotBlank() || tags.containsKey("tourism") || tags["leisure"] != null
        if (named) {
            if (ROCK_NAME.containsMatchIn(name) && nat != "peak") put("rocks", if (area) 0.85 else 0.7)
            if (GORGE_NAME.containsMatchIn(name)) put("gorge", 0.8)
            if (FALLS_NAME.containsMatchIn(name)) put("waterfall", 0.8)
            if (MOSS_NAME.containsMatchIn(name)) put("moss", if (Regex("hemlock|old.?growth|natural area|primeval|virgin", RegexOption.IGNORE_CASE).containsMatchIn(name)) 0.9 else 0.65)
            if (FIELD_NAME.containsMatchIn(name) && !Regex("boulder ?fields?|oil ?field|ball ?field|athletic", RegexOption.IGNORE_CASE).containsMatchIn(name)) put("fields", 0.7)
            if (VISTA_NAME.containsMatchIn(name)) put("vista", 0.75)
            if (WET_NAME.containsMatchIn(name)) put("wetland", 0.75)
            if (CAVE_NAME.containsMatchIn(name)) put("caves", 0.8)
        }
        // Damp eastern rock cities and gorges are where moss and lichen are thickest.
        val rocks = out["rocks"] ?: 0.0
        val gorge = out["gorge"] ?: 0.0
        if (rocks >= 0.7) put("moss", 0.45)
        if (gorge >= 0.8) put("moss", 0.5)
        return out.filterValues { it > 0.0 }
    }

    /** A plain noun for what the place is. */
    fun kind(tags: Map<String, String>, subjects: Map<String, Double>): String {
        val name = tags["name"].orEmpty()
        val nat = tags["natural"].orEmpty()
        return when {
            tags["waterway"] == "waterfall" || nat == "waterfall" -> "waterfall"
            nat == "cliff" -> "cliff"
            nat == "arch" -> "rock arch"
            nat in setOf("bare_rock", "rock", "stone", "boulder", "blockfield") -> "rock formation"
            nat == "cave_entrance" -> "cave"
            nat == "rock_shelter" -> "rock shelter"
            nat == "peak" -> "summit"
            nat == "valley" || nat == "gorge" -> "gorge"
            nat == "wetland" -> tags["wetland"]?.takeIf { it in setOf("bog", "fen", "marsh", "swamp") } ?: "wetland"
            nat in setOf("grassland", "heath", "meadow") || tags["landuse"] == "meadow" -> "meadow"
            tags["tourism"] == "viewpoint" -> "viewpoint"
            subjects.containsKey("quarry") -> "old quarry"
            subjects["history"] ?: 0.0 >= 1.0 -> "covered bridge"
            tags.containsKey("historic") -> "historic site"
            name.contains("State Park", true) -> "state park"
            name.contains("Natural Area", true) -> "natural area"
            tags["leisure"] == "nature_reserve" || tags["boundary"] == "protected_area" -> "preserve"
            tags["leisure"] == "park" -> "park"
            tags["tourism"] == "attraction" -> "attraction"
            else -> subjects.maxByOrNull { it.value }?.key?.let { BY_KEY[it]?.label?.lowercase() } ?: "place"
        }
    }

    /** Signs that mappers and managers think the place is worth a visit, 0..1 (independent of fame). */
    fun quality(tags: Map<String, String>): Double {
        var q = 0.25
        if (tags["tourism"] == "attraction") q += 0.2
        if (tags.containsKey("description")) q += 0.15
        if (tags.containsKey("website") || tags.containsKey("url") || tags.containsKey("contact:website")) q += 0.15
        if (tags.containsKey("image") || tags.containsKey("wikimedia_commons")) q += 0.15
        if (tags["leisure"] == "nature_reserve" || tags["boundary"] == "protected_area") q += 0.1
        if (tags.containsKey("wikidata") || tags.containsKey("wikipedia")) q += 0.1
        if (tags.size >= 8) q += 0.05
        return q.coerceAtMost(1.0)
    }
}
