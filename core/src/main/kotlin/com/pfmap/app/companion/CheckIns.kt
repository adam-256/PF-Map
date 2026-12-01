package com.pfmap.app.companion

import com.pfmap.app.trip.Dates
import com.pfmap.app.wander.Clock
import com.pfmap.app.wander.WanderDay
import com.pfmap.app.wander.Zones

/**
 * When the companion speaks first: a morning brief around sunrise (today's walks, light, shower,
 * camp) and an evening check-in after camp arrival (how did it go?). Deterministic and cheap, so it
 * can run in the background without waking the model; the model handles the replies.
 */
object CheckIns {
    data class Due(val key: String, val title: String, val text: String)

    fun due(days: List<WanderDay>, nowUtc: Long, sent: Set<String>): Due? {
        for (d in days) {
            val sunrise = Zones.toUtcMillis(d.date, d.sun.sunrise, d.timeZone)
            val am = "am-${d.date}"
            if (am !in sent && nowUtc in (sunrise - 75 * 60_000L)..(sunrise + 150 * 60_000L)) return Due(am, "Day ${d.day}: ${d.area.removePrefix("around ")}", morning(d))
            val camp = d.events.firstOrNull { it.kind == "camp" }
            val pm = "pm-${d.date}"
            if (camp != null && pm !in sent && nowUtc in (camp.startUtc + 20 * 60_000L)..(camp.startUtc + 4 * 3_600_000L)) return Due(pm, "How was today?", evening(d))
        }
        return null
    }

    fun morning(d: WanderDay): String = buildString {
        append("Good morning. Day ${d.day}, ${d.weekday}: ${d.mode} ${d.area}.\n")
        append("Sunrise ${Clock.fmt(d.sun.sunrise)}, golden hour until ${Clock.fmt(d.sun.goldenMorning.end)}.")
        if (d.outings.isNotEmpty()) append(" Walks: ${d.outings.joinToString { it.name }}.")
        d.events.firstOrNull { it.kind == "shower" }?.let { append(" Shower ${it.start} at ${it.title.substringAfter("· ").ifBlank { it.title }}.") }
        if (d.workMin > 0) append(" Work today: about ${d.workMin / 60}h ${d.workMin % 60}m.")
        d.camp?.let { append(" Camp tonight: ${it.name}.") }
        d.notes.firstOrNull { it.startsWith("Forecast") }?.let { append("\n$it") }
    }

    fun evening(d: WanderDay): String = buildString {
        append("You should be at ${d.camp?.name ?: "camp"} by now.")
        if (d.outings.isNotEmpty()) append(" How were ${d.outings.joinToString(" and ") { it.name }}? Give each a 1–5 and I'll remember what you like.")
        else append(" How did today go?")
    }

    /** "near Kettle Creek · Day 2 of 5, travel; camp tonight: …" for the [context] line. */
    fun contextFor(days: List<WanderDay>, nowUtc: Long): String {
        val today = days.firstOrNull { d ->
            val start = Zones.toUtcMillis(d.date, 0, d.timeZone)
            nowUtc in start until start + 86_400_000L
        } ?: return if (days.isNotEmpty() && nowUtc < Zones.toUtcMillis(days.first().date, 0, days.first().timeZone))
            "trip starts ${Dates.short(days.first().date)}" else ""
        val next = today.events.firstOrNull { it.endUtc > nowUtc }?.let { "next: ${it.start} ${it.title}" }
        return listOfNotNull("trip day ${today.day} of ${days.size}, ${today.mode} ${today.area}", next, today.camp?.let { "camp tonight: ${it.name}" })
            .joinToString("; ")
    }
}
