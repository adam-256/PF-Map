package com.pfmap.app.trip

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads camp spots from a file the user picked (GPX waypoints, KML placemarks, or a CSV with latitude
 * and longitude columns, such as a personal iOverlander or Campendium export). The spots stay on the
 * phone and are only used for this user's own planning.
 */
object CampImport {
    /** iOverlander-style categories worth sleeping at; rows of other categories (fuel, water...) are skipped. */
    private val CAMP_CATEGORY = Regex("camp|wild|informal|overnight|boondock|dispersed|rest area|parking", RegexOption.IGNORE_CASE)

    fun parse(fileName: String, text: String): List<Camp> {
        val t = text.trimStart('﻿', ' ', '\n', '\r', '\t')
        val spots = when {
            fileName.endsWith(".gpx", true) || t.contains("<gpx", true) -> parseXml(t, "wpt")
            fileName.endsWith(".kml", true) || t.contains("<kml", true) -> parseXml(t, "Placemark")
            else -> parseCsv(t)
        }
        return spots.distinctBy { "%.5f,%.5f".format(it.lat, it.lng) }
    }

    private fun camp(i: Int, name: String, lat: Double, lng: Double, note: String) = Camp(
        id = "mine-%.5f_%.5f".format(lat, lng), name = name.ifBlank { "Imported spot ${i + 1}" }.take(90),
        lat = lat, lng = lng, tier = 2, src = "mine", note = note.replace(Regex("\\s+"), " ").trim().take(240),
    )

    private fun parseXml(text: String, tag: String): List<Camp> {
        val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        val doc = f.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray()))
        val nodes = doc.getElementsByTagName(tag)
        val out = ArrayList<Camp>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? Element ?: continue
            fun child(n: String) = e.getElementsByTagName(n).let { if (it.length > 0) it.item(0).textContent.orEmpty() else "" }
            val (lat, lng) = if (tag == "wpt") {
                (e.getAttribute("lat").toDoubleOrNull() ?: continue) to (e.getAttribute("lon").toDoubleOrNull() ?: continue)
            } else {
                val c = child("coordinates").trim().split(Regex("[,\\s]+"))
                if (c.size < 2) continue
                (c[1].toDoubleOrNull() ?: continue) to (c[0].toDoubleOrNull() ?: continue)
            }
            val type = child("type")
            if (type.isNotBlank() && !CAMP_CATEGORY.containsMatchIn(type)) continue
            out += camp(out.size, child("name").trim(), lat, lng, child("desc").ifBlank { child("description") })
        }
        return out.filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
    }

    private fun parseCsv(text: String): List<Camp> {
        val rows = csvRows(text)
        if (rows.size < 2) return emptyList()
        val head = rows[0].map { it.trim().lowercase() }
        fun col(vararg names: String) = head.indexOfFirst { h -> names.any { h == it } }
        val iLat = col("latitude", "lat")
        val iLng = col("longitude", "lng", "lon", "long")
        if (iLat < 0 || iLng < 0) return emptyList()
        val iName = col("name", "title", "location name")
        val iCat = col("category", "type")
        val iDesc = col("description", "notes", "desc")
        val out = ArrayList<Camp>()
        for (r in rows.drop(1)) {
            val lat = r.getOrNull(iLat)?.trim()?.toDoubleOrNull() ?: continue
            val lng = r.getOrNull(iLng)?.trim()?.toDoubleOrNull() ?: continue
            if (iCat >= 0 && !CAMP_CATEGORY.containsMatchIn(r.getOrNull(iCat).orEmpty())) continue
            out += camp(out.size, r.getOrNull(iName).orEmpty().trim(), lat, lng, r.getOrNull(iDesc).orEmpty())
        }
        return out
    }

    /** RFC 4180-ish: quoted fields, doubled quotes, newlines inside quotes. */
    internal fun csvRows(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == ',' -> { row += cell.toString(); cell.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row += cell.toString(); cell.clear()
                    if (row.any { it.isNotEmpty() }) rows += row
                    row = ArrayList()
                }
                else -> cell.append(ch)
            }
            i++
        }
        row += cell.toString()
        if (row.any { it.isNotEmpty() }) rows += row
        return rows
    }
}
