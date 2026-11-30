package com.pfmap.app.wander

import com.pfmap.app.trip.Dates
import com.pfmap.app.trip.DayKind
import com.pfmap.app.trip.LatLng
import com.pfmap.app.trip.Plan
import com.pfmap.app.trip.Planner
import com.pfmap.app.trip.Trip
import com.pfmap.app.trip.TripData
import kotlin.math.max

/**
 * Timed days for a plan made with the trip planner (the A-to-B trips): the morning workout and
 * shower at the club, the day's drive, and the camp. Same shape as composed trips, so both go to
 * the same calendar code.
 */
object PlanCalendar {
    fun days(trip: Trip, plan: Plan, data: TripData, showerMin: Int = 45): List<WanderDay> {
        val out = ArrayList<WanderDay>()
        var prev = LatLng(trip.stops.first().lat, trip.stops.first().lng)
        for (d in plan.days) {
            val gym = data.gymById[d.gymId]
            val camp = d.campId?.let { data.campById[it] }
            val anchor = gym?.let { LatLng(it.lat, it.lng) } ?: camp?.pos ?: prev
            val tz = Zones.at(anchor.lat, anchor.lng, data.gyms)
            val sun = Sun.day(d.date, anchor.lat, anchor.lng, tz)
            val events = ArrayList<Event>()
            fun ev(kind: String, s: Int, e: Int, title: String, place: String = "", pos: LatLng? = null, url: String = "", note: String = "") {
                events += Event(d.date, Clock.fmt(s), Clock.fmt(e), Zones.toUtcMillis(d.date, s, tz), Zones.toUtcMillis(d.date, e, tz), kind, title, place, pos?.lat, pos?.lng, url, note)
            }
            var t = max(7 * 60, (sun.sunrise / 15) * 15)
            if (gym != null) {
                val toGym = d.legs.firstOrNull()?.minutes?.let { (it * (1 + trip.rules.padPercent / 100.0)).toInt() } ?: 0
                t += toGym
                OpeningHours.window(gym.hours, Weekdays.index(d.date))?.let { w -> if (t < w.first) t = w.first }
                ev("shower", t, t + showerMin, "Planet Fitness · ${gym.city.ifBlank { gym.name }}", gym.fullAddress, LatLng(gym.lat, gym.lng), gym.url)
                t += showerMin
            }
            val rest = (d.driveMin - (d.legs.firstOrNull()?.minutes?.let { (it * (1 + trip.rules.padPercent / 100.0)).toInt() } ?: 0)).coerceAtLeast(0)
            val dest = when {
                d.dayKind == DayKind.FINAL -> trip.stops.last().name
                camp != null -> camp.name
                else -> d.segLabel
            }
            if (rest > 0) {
                ev("drive", t, t + rest, "Drive to $dest", note = "${Planner.fmtMin(rest)}, about ${d.miles} mi")
                t += rest
            }
            if (camp != null && d.dayKind != DayKind.FINAL) {
                ev("camp", t, t + 30, "Camp · ${camp.name}", camp.place, camp.pos, camp.url, camp.sourceLabel)
            }
            out += WanderDay(
                day = d.day, date = d.date, weekday = Weekdays.long(d.date), timeZone = tz,
                mode = d.dayKind.name.lowercase(), area = d.segLabel, sun = sun, outings = emptyList(),
                gym = gym?.let { GymRef(it.id, it.name, it.fullAddress, it.lat, it.lng, it.hours, it.phone) },
                showered = "morning", workMin = 0, driveMin = d.driveMin,
                camp = camp?.let { CampRef(it.id, it.name, it.lat, it.lng, it.sourceLabel, it.place, it.note, it.url) },
                events = events,
                notes = listOfNotNull(camp?.let { Planner.seasonWarning(it, d.date) }) +
                    plan.problems.filter { it.day == d.day }.map { it.message },
            )
            camp?.let { prev = it.pos }
        }
        return out
    }

    /** First and last date, for display. */
    fun span(days: List<WanderDay>): String =
        if (days.isEmpty()) "" else "${Dates.short(days.first().date)} – ${Dates.short(days.last().date)}"
}
