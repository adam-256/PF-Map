package com.pfmap.app.trip

import kotlinx.serialization.Serializable

/** A drive-in dispersed camping area, as published by scripts/update_camps.py. */
@Serializable
data class Camp(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    /** 1 = official USFS dispersed area/road, 2 = mapped as dispersed in OSM, 3 = free primitive site in OSM. */
    val tier: Int = 3,
    val src: String = "osm",
    val area: String = "",
    val url: String = "",
    val season: String = "",
    val note: String = "",
    /** Public land the site sits on (from OpenStreetMap protected areas), if known. */
    val land: String = "",
    /** Metres to the nearest road a car can route on; -1 if unchecked. */
    val road: Int = -1,
    /** "free" | "paid" | "" (the source doesn't say). */
    val fee: String = "",
    /** Sleeping in a motor vehicle: "yes" | "no" | "". */
    val vehicle: String = "",
    /** "drive" (a car reaches the site) | "walk" | "". */
    val access: String = "",
) {
    val pos: LatLng get() = LatLng(lat, lng)

    val sourceLabel: String
        get() = when (src) {
            "usfs" -> "USFS dispersed camping area"
            "mvum" -> "USFS road open to dispersed camping"
            "blm" -> "BLM land along a designated road"
            "fs-road" -> "National forest road open to cars (MVUM)"
            "mine" -> "Your imported spot"
            "pa-sf" -> "PA state forest motorized campsite (permit)"
            "ny-dec" -> "NYS DEC roadside primitive campsite"
            else -> when {
                tier <= 2 -> "Dispersed site (OpenStreetMap)"
                name.startsWith("Unnamed") -> "Primitive spot on public land (OpenStreetMap)"
                else -> "Free primitive site (OpenStreetMap)"
            }
        }

    /** Where it is, for one-line display: the managing area or the public land it's on. */
    val place: String get() = area.ifBlank { land }
}

@Serializable
data class CampsFile(
    val version: String,
    val generated: String,
    val source: String = "",
    val count: Int = 0,
    val camps: List<Camp> = emptyList(),
)

@Serializable
data class CampsMeta(val version: String, val generated: String, val source: String = "", val count: Int = 0)

/** A place the trip starts at, passes through, stays around, or ends at. */
@Serializable
data class Stop(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    /** Whole days spent around this stop (via stops only). 0 = pass through. */
    val stayDays: Int = 0,
    /** While staying, every camp must be within this many minutes of the stop. */
    val radiusMin: Int = 60,
    /**
     * Sleep within [radiusMin] of this stop the night you reach it, even when not staying, so the next
     * morning can start here (a walk before the drive on). Implied by [stayDays] > 0.
     */
    val sleepNear: Boolean = false,
) {
    val pos: LatLng get() = LatLng(lat, lng)

    /** Whether the arrival night's camp is tied to this stop. */
    val anchored: Boolean get() = stayDays > 0 || sleepNear
}

@Serializable
enum class LegMode {
    /** Takes whatever days are left to hit the trip length. */
    FILL,

    /** As few days as the daily driving limit allows. */
    FASTEST,

    /** Exactly [Leg.days] days. */
    FIXED,
}

@Serializable
data class Leg(val mode: LegMode = LegMode.FILL, val days: Int = 3)

@Serializable
enum class Pace(val label: String, val blurb: String) {
    MOVE_DAILY("New camp daily", "Move to a new camp almost every night"),
    BALANCED("Balanced", "Even drives, a rest day when it fits"),
    LINGER("Linger", "Fewer, longer drives and more nights per camp"),
}

@Serializable
data class Rules(
    /** Hard limit on driving per day (minutes, after padding). */
    val maxDriveMin: Int = 360,
    /** Every morning starts at a Planet Fitness at most this far from where you slept. */
    val maxToGymMin: Int = 60,
    /** Most nights in a row at one camp. */
    val maxNightsPerCamp: Int = 3,
    /** Added to router drive times for fuel, food and slow roads. */
    val padPercent: Int = 10,
    /** Only official / explicitly dispersed sites (tiers 1-2). */
    val verifiedOnly: Boolean = false,
    /** Only sites a car can drive to (not park-and-walk). */
    val driveInOnly: Boolean = true,
    /** Only sites where sleeping in a motor vehicle is allowed. */
    val vehicleOnly: Boolean = true,
    /** Only free sites. */
    val freeOnly: Boolean = true,
    val pace: Pace = Pace.BALANCED,
)

/** A user's choice for one day; re-planning keeps it. Keyed by segment so timeline edits elsewhere don't move it. */
@Serializable
data class Pin(val seg: String, val off: Int, val campId: String? = null, val gymId: String? = null)

@Serializable
data class Trip(
    val name: String = "Road trip",
    /** ISO yyyy-MM-dd. */
    val startDate: String,
    val targetDays: Int = 39,
    /** Start, any number of via stops, end. */
    val stops: List<Stop>,
    /** One per consecutive pair of stops. */
    val legs: List<Leg>,
    val rules: Rules = Rules(),
    val pins: List<Pin> = emptyList(),
    /** Camp ids and club ids never to use. */
    val avoidCamps: Set<String> = emptySet(),
    val avoidGyms: Set<String> = emptySet(),
) {
    fun normalized(): Trip {
        val ls = (0 until (stops.size - 1).coerceAtLeast(0)).map { legs.getOrNull(it) ?: Leg() }
            .map { if (it.days < 1) it.copy(days = 1) else it }
        val ss = stops.mapIndexed { i, s ->
            if (i == 0 || i == stops.lastIndex) s.copy(stayDays = 0) else s.copy(stayDays = s.stayDays.coerceIn(0, 60))
        }
        return copy(stops = ss, legs = ls, targetDays = targetDays.coerceIn(1, 365))
    }

    companion object {
        fun legKey(from: Stop, to: Stop) = "leg:${from.id}>${to.id}"
        fun stayKey(stop: Stop) = "stay:${stop.id}"
    }
}

enum class DayKind { TRAVEL, ARRIVE, STAY, FINAL }

@Serializable
data class DriveLeg(
    val from: LatLng,
    val to: LatLng,
    /** Router minutes (unpadded). */
    val minutes: Double,
    val miles: Double,
    val verified: Boolean,
)

@Serializable
data class PlanDay(
    val day: Int,
    val date: String,
    val seg: String,
    val off: Int,
    val segLabel: String,
    val kind: String,
    val legIndex: Int,
    val gymId: String,
    val campId: String?,
    val visitStopId: String?,
    val legs: List<DriveLeg>,
    /** Padded total, what the daily limit is checked against. */
    val driveMin: Int,
    val miles: Int,
    val stayedPut: Boolean,
    val campPinned: Boolean,
    val gymPinned: Boolean,
) {
    val dayKind: DayKind get() = DayKind.valueOf(kind)
    val verified: Boolean get() = legs.all { it.verified }
}

@Serializable
enum class Severity { INFO, WARN, ERROR }

@Serializable
enum class FixKind { ADD_DAY_TO_LEG, LENGTHEN_TRIP, ALLOW_PRIMITIVE, RAISE_DRIVE_LIMIT, RAISE_GYM_LIMIT, RETRY_ROUTING, ALLOW_PAID }

@Serializable
data class Fix(val kind: FixKind, val label: String, val leg: Int = -1, val value: Int = 0)

@Serializable
data class Problem(val day: Int, val severity: Severity, val message: String, val fix: Fix? = null)

@Serializable
data class Plan(
    /** Hash of the trip definition this plan was computed for. */
    val tripHash: Int,
    val days: List<PlanDay>,
    val legDays: List<Int>,
    val problems: List<Problem>,
    val totalMiles: Int,
    val totalDriveMin: Int,
    val estimatedLegs: Int,
    val computedAt: String,
)
