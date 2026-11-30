package com.pfmap.app.wander

import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.Planner
import java.security.MessageDigest

/**
 * iCalendar (RFC 5545) for a composed trip: an all-day summary per day plus the timed walks, showers,
 * work blocks, drives and camps. Times are written in UTC, which every calendar converts correctly,
 * so a trip that crosses a time zone line still lands at the right local hour.
 */
object Ics {
    fun compose(c: Composition, calendarName: String = "Cloud Wandering", nowMillis: Long = System.currentTimeMillis()): String =
        calendar(calendarName, c.days, c.title, nowMillis)

    fun calendar(calendarName: String, days: List<WanderDay>, seed: String, nowMillis: Long = System.currentTimeMillis()): String {
        val sb = StringBuilder()
        fun line(s: String) { fold(s, sb) }
        line("BEGIN:VCALENDAR")
        line("VERSION:2.0")
        line("PRODID:-//Cloud Wandering//Trip composer//EN")
        line("CALSCALE:GREGORIAN")
        line("METHOD:PUBLISH")
        line("X-WR-CALNAME:${text(calendarName)}")
        val stamp = utc(nowMillis)
        for (d in days) {
            line("BEGIN:VEVENT")
            line("UID:${uid(seed, d.date, "day")}")
            line("DTSTAMP:$stamp")
            line("DTSTART;VALUE=DATE:${d.date.replace("-", "")}")
            line("DTEND;VALUE=DATE:${Dates.plusDays(d.date, 1).replace("-", "")}")
            line("SUMMARY:${text("Day ${d.day} · ${d.area.replaceFirstChar { it.uppercase() }}")}")
            val desc = buildList {
                add("${d.mode.replaceFirstChar { it.uppercase() }} day · ${d.sun.describe()}")
                if (d.outings.isNotEmpty()) add("Walks: " + d.outings.joinToString("; ") { "${it.name} (${it.kind})" })
                d.gym?.let { add("Shower (${d.showered}): ${it.name}, ${it.address}") }
                if (d.workMin > 0) add("Work: ${Planner.fmtMin(d.workMin)}")
                add("Driving: ${Planner.fmtMin(d.driveMin)}")
                d.camp?.let { add("Camp: ${it.name} · ${it.source}" + (if (it.land.isNotBlank()) " · ${it.land}" else "")) }
                addAll(d.notes)
            }.joinToString("\n")
            line("DESCRIPTION:${text(desc)}")
            line("TRANSP:TRANSPARENT")
            line("END:VEVENT")
            for (e in d.events) {
                line("BEGIN:VEVENT")
                line("UID:${uid(seed, d.date, e.start + e.kind + e.title)}")
                line("DTSTAMP:$stamp")
                line("DTSTART:${utc(e.startUtc)}")
                line("DTEND:${utc(e.endUtc)}")
                line("SUMMARY:${text(e.title)}")
                val loc = listOf(e.place, e.lat?.let { "%.5f,%.5f".format(java.util.Locale.US, it, e.lng) }).filter { !it.isNullOrBlank() }.joinToString(" · ")
                if (loc.isNotBlank()) line("LOCATION:${text(loc)}")
                if (e.lat != null && e.lng != null) line("GEO:${"%.5f;%.5f".format(java.util.Locale.US, e.lat, e.lng)}")
                val notes = listOfNotNull(e.notes.ifBlank { null }, e.lat?.let { "Directions: https://www.google.com/maps/dir/?api=1&destination=${"%.5f,%.5f".format(java.util.Locale.US, it, e.lng)}" }, e.url.ifBlank { null })
                if (notes.isNotEmpty()) line("DESCRIPTION:${text(notes.joinToString("\n"))}")
                if (e.url.isNotBlank()) line("URL:${e.url}")
                line("CATEGORIES:${e.kind.uppercase()}")
                line("TRANSP:${if (e.kind == "camp" || e.kind == "break") "TRANSPARENT" else "OPAQUE"}")
                line("END:VEVENT")
            }
        }
        line("END:VCALENDAR")
        return sb.toString()
    }

    /** yyyyMMdd'T'HHmmss'Z' without java.time. */
    fun utc(ms: Long): String {
        val date = Dates.fromEpochMillis(ms).replace("-", "")
        val sec = Math.floorMod(ms, 86_400_000L) / 1000
        return "%sT%02d%02d%02dZ".format(date, sec / 3600, (sec / 60) % 60, sec % 60)
    }

    private fun uid(seed: String, date: String, what: String): String {
        val h = MessageDigest.getInstance("SHA-1").digest("$seed|$date|$what".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return "$h@cloudwandering"
    }

    private fun text(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\n", "\\n")

    /** Lines longer than 75 octets continue on the next line after a space; every line ends CRLF. */
    private fun fold(s: String, sb: StringBuilder) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= 75) { sb.append(s).append("\r\n"); return }
        var i = 0
        var first = true
        val cps = s.codePoints().toArray()
        var cur = StringBuilder()
        var curLen = 0
        val limit = { if (first) 75 else 74 }
        for (cp in cps) {
            val str = String(Character.toChars(cp))
            val n = str.toByteArray(Charsets.UTF_8).size
            if (curLen + n > limit()) {
                if (!first) sb.append(' ')
                sb.append(cur).append("\r\n")
                cur = StringBuilder(); curLen = 0; first = false
            }
            cur.append(str); curLen += n
            i++
        }
        if (!first) sb.append(' ')
        sb.append(cur).append("\r\n")
    }
}
