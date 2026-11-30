package com.pfmap.app.wander

/**
 * The opening hours clubs publish ("Mo-Th 05:00-23:00; Fr 05:00-21:00; Sa-Su 07:00-19:00", "24/7"),
 * reduced to one window per weekday so a shower is never scheduled at a locked door.
 */
object OpeningHours {
    private val DAYS = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
    private val RULE = Regex("""^((?:Mo|Tu|We|Th|Fr|Sa|Su)(?:-(?:Mo|Tu|We|Th|Fr|Sa|Su))?(?:,(?:Mo|Tu|We|Th|Fr|Sa|Su)(?:-(?:Mo|Tu|We|Th|Fr|Sa|Su))?)*)\s+(.+)$""")
    private val SPAN = Regex("""(\d{1,2}):(\d{2})-(\d{1,2}):(\d{2})""")

    /** Open minute .. close minute on weekday [day] (0 = Monday); 0..1440 when open all day; null if unknown or closed. */
    fun window(raw: String, day: Int): IntRange? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s == "24/7") return 0..1440
        var found: IntRange? = null
        var mentioned = false
        for (rule in s.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            val m = RULE.find(rule) ?: continue
            val days = HashSet<Int>()
            for (part in m.groupValues[1].split(',')) {
                val ends = part.split('-').map { DAYS.indexOf(it) }
                if (ends.size == 2) { var d = ends[0]; while (true) { days += d; if (d == ends[1]) break; d = (d + 1) % 7 } } else days += ends[0]
            }
            if (day !in days) continue
            mentioned = true
            val body = m.groupValues[2].trim()
            if (body.equals("off", true) || body.equals("closed", true)) { found = null; continue }
            val t = SPAN.find(body) ?: continue
            val open = t.groupValues[1].toInt() * 60 + t.groupValues[2].toInt()
            var close = t.groupValues[3].toInt() * 60 + t.groupValues[4].toInt()
            // Published "00:00-11:59" is a mangled 24-hour day (12:00 AM to 11:59 PM).
            if (open == 0 && close == 11 * 60 + 59) close = 1440
            if (close <= open) close += 1440 // past midnight
            found = open..minOf(close, 1440)
        }
        return if (mentioned) found else null
    }
}
