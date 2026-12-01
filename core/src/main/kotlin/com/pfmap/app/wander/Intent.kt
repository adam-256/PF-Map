package com.pfmap.app.wander

import kotlinx.serialization.Serializable

/** A named point an agent got from a tool (geocode / find_places), never made up. */
@Serializable
data class NamedPoint(val name: String, val lat: Double, val lng: Double)

/** Paid work that has to fit around the wandering (gig delivery by default). */
@Serializable
data class WorkPlan(
    val label: String = "DoorDash",
    /** Hours per Monday–Sunday week. 0 = no work. */
    val weeklyHours: Double = 0.0,
    val maxDailyHours: Double = 9.0,
    /** Weekdays never worked ("SUN", "MON", ...). */
    val offDays: List<String> = emptyList(),
    /**
     * Assume the days of a week that fall outside the trip carry their share, so a short trip only
     * owes its pro-rated part. False = the trip days must cover the whole week's hours.
     */
    val offTripDaysCount: Boolean = true,
)

@Serializable
data class ShowerPlan(
    /** "after_outing" (morning, after any walk: the default), "first_thing", or "evening". */
    val timing: String = "after_outing",
    val minutes: Int = 40,
)

/**
 * Whole days that may go to recreation when one area is rich enough. Taken all-or-nothing, and only
 * when it scores better than moving on.
 */
@Serializable
data class RecBlock(
    /** Consecutive weekdays, e.g. ["MON", "TUE"]. */
    val days: List<String>,
    /** The area needs at least this many good places (score >= 0.45) within ~35 km. */
    val minPlaces: Int = 6,
    /**
     * "evening_last_day": no shower during the block, one on the last block day's evening at the
     * nearest club — unless that club is more than [maxDetourMin] away, then "mornings_around":
     * a shower first thing on the block's first morning and the normal one the morning after.
     * "daily": the usual shower every day.
     */
    val shower: String = "evening_last_day",
    val maxDetourMin: Int = 40,
)

/** A per-date change: "no work on the 7th", "shower in the evening on the 8th". */
@Serializable
data class DayOverride(
    val date: String,
    val workHours: Double? = null,
    val recreation: Boolean? = null,
    /** "after_outing", "first_thing", "evening", "none". */
    val shower: String? = null,
)

/**
 * What the person wants, structured. Agents build this through conversation (broad wishes -> taste
 * and constraints), call compose_trip, show the result, adjust a field or two, and call again.
 */
@Serializable
data class Intent(
    val title: String = "Cloud Wandering",
    val start: NamedPoint,
    /** Where to finish. Leave out and give [heading] for an open-ended trip. */
    val end: NamedPoint? = null,
    /** "southwest", "SW" or degrees clockwise from north; used when [end] is missing. */
    val heading: String = "",
    /** True when [end] is home: the last day arrives there instead of camping. */
    val endIsHome: Boolean = false,
    /** yyyy-MM-dd of the first morning. */
    val startDate: String,
    val days: Int = 4,
    val taste: Taste = Taste(),
    /** Place ids ("osm:w123") or names that must be included. */
    val mustSee: List<String> = emptyList(),
    /** Place ids or names never to route to. */
    val avoid: List<String> = emptyList(),
    /** Limit on driving per day, minutes. */
    val maxDriveMin: Int = 180,
    /** How far either side of the line of travel to look for places, km. */
    val corridorKm: Double = 40.0,
    /** Camps within this many minutes of the next morning's area. */
    val campRadiusMin: Int = 35,
    /** A Planet Fitness within this many minutes of each camp. */
    val maxToGymMin: Int = 45,
    val verifiedCampsOnly: Boolean = false,
    /** Only camps a car can drive to. */
    val driveInOnly: Boolean = true,
    /** Only camps where sleeping in a motor vehicle is allowed. */
    val vehicleOnly: Boolean = true,
    /** Only free camps. */
    val freeOnly: Boolean = true,
    val work: WorkPlan = WorkPlan(),
    val shower: ShowerPlan = ShowerPlan(),
    val recBlocks: List<RecBlock> = emptyList(),
    val overrides: List<DayOverride> = emptyList(),
    /** Earliest start of a morning, "HH:mm" (default: the start of golden hour, not before 06:00). */
    val earliestStart: String = "",
)

/** The planner rules an intent implies, for camp filtering. */
fun Intent.campRules(): com.pfmap.app.trip.Rules = com.pfmap.app.trip.Rules(
    maxDriveMin = maxDriveMin, maxToGymMin = maxToGymMin, verifiedOnly = verifiedCampsOnly,
    driveInOnly = driveInOnly, vehicleOnly = vehicleOnly, freeOnly = freeOnly,
)

object Weekdays {
    val NAMES = listOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
    private val LONG = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

    /** 0 = Monday. */
    fun index(date: String): Int = Math.floorMod(com.pfmap.app.trip.Dates.toEpochDay(date) + 3, 7L).toInt()
    fun short(date: String) = NAMES[index(date)]
    fun long(date: String) = LONG[index(date)]
    fun parse(s: String): Int = NAMES.indexOfFirst { s.trim().uppercase().startsWith(it) }
}
