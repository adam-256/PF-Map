package com.pfmap.app.tools

import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.Planner
import com.pfmap.app.wander.Composition
import com.pfmap.app.wander.WanderDay

/** Plain text a model (or a person in a terminal) can read: one block per day, times in local time. */
object Render {
    fun composition(c: Composition, id: String): String = buildString {
        append("# ${c.title} — trip $id\n")
        append(c.choice).append('\n')
        if (c.alternatives.isNotEmpty()) append("Also considered: ${c.alternatives.joinToString("; ")}\n")
        append('\n')
        for (d in c.days) append(day(d)).append('\n')
        if (c.problems.isNotEmpty()) {
            append("Notes:\n")
            c.problems.forEach { append("- ").append(it).append('\n') }
        }
        if (c.areas.isNotEmpty()) {
            append("\nRichest areas along the way: ")
            append(c.areas.take(6).joinToString("; ") { "${it.name.removePrefix("around ")} (${it.goodPlaces} good places: ${it.top.take(3).joinToString(", ")})" })
            append('\n')
        }
        append("\nSources: ${c.sources.joinToString("; ")}. Check closures and local rules before camping.\n")
        append("Next: export_calendar with tripId \"$id\" to put it on the calendar, or edit the intent and compose again.")
    }

    fun day(d: WanderDay): String = buildString {
        append("## Day ${d.day} · ${d.weekday} ${Dates.short(d.date)} · ${d.mode} · ${d.area}\n")
        append("Light: ${d.sun.describe()} (${d.timeZone})\n")
        for (e in d.events) {
            append("- ${e.start}–${e.end} ${e.title}")
            if (e.place.isNotBlank() && e.kind != "outing") append(" (${e.place})")
            if (e.notes.isNotBlank()) append(" — ${e.notes}")
            append('\n')
        }
        d.camp?.let { append("Camp: ${it.name} · ${it.source}${if (it.land.isNotBlank()) " · ${it.land}" else ""} · ${"%.5f".format(it.lat)}, ${"%.5f".format(it.lng)}\n") }
        append("Totals: work ${Planner.fmtMin(d.workMin)}, driving ${Planner.fmtMin(d.driveMin)}, shower ${d.showered}\n")
        d.notes.forEach { append("! ").append(it).append('\n') }
    }
}
