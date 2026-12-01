package com.pfmap.app.tools

import com.pfmap.app.data.Club
import com.pfmap.app.trip.DriveTimes
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.Router
import com.pfmap.app.trip.TripData
import com.pfmap.app.wander.Composer
import com.pfmap.app.wander.Composition
import com.pfmap.app.wander.OpenMeteo
import com.pfmap.app.wander.PlaceCatalog
import kotlinx.serialization.Serializable
import java.io.File

/** A place a geocoder found. */
@Serializable
data class Found(val name: String, val lat: Double, val lng: Double, val type: String, val source: String)

/** Which composed trips a named calendar holds. */
@Serializable
data class CalendarState(val name: String, val trips: List<String> = emptyList())

/**
 * What the shared tools need from wherever they run: the agent server on a computer, or the phone app
 * (where the in-app companion calls the very same tools).
 */
interface ToolHost {
    val clubs: List<Club>
    val dataNote: String
    val catalog: PlaceCatalog
    val times: DriveTimes
    val router: Router?
    val weather: OpenMeteo
    fun tripData(): TripData
    fun composer(verify: Boolean, withWeather: Boolean): Composer
    fun saveRoutes(): Any?
    fun geocode(query: String, near: LatLng?): List<Found>
    fun saveComposition(id: String, c: Composition)
    fun loadComposition(id: String): Composition?
    fun calendarState(name: String): CalendarState
    fun saveCalendar(state: CalendarState, ics: String): File
    fun feedUrl(name: String): String?
    fun refresh(): String
    fun importCamps(fileName: String, text: String, replace: Boolean): Pair<Int, Int>
}
