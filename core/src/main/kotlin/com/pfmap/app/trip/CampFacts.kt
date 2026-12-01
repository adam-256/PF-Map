package com.pfmap.app.trip

/** What's known about a camp: yes, no, or the sources don't say. */
enum class Known { YES, NO, UNKNOWN }

/**
 * The three questions a car camper asks of a site, answered from the published facts (fee, vehicle,
 * access), the measured distance to a drivable road, and what each source guarantees. A filter that's
 * on accepts only YES: a site the data can't vouch for is left out rather than risked.
 */
object CampFacts {
    /** Sources whose spots lie on a road the agency designates for motor vehicles. */
    private val ON_ROAD = setOf("blm", "fs-road", "mvum")

    /** Can a car drive to the site itself (not park and walk)? */
    fun driveIn(c: Camp): Known = when {
        c.src == "mine" -> Known.YES
        c.access == "drive" -> Known.YES
        c.access == "walk" -> Known.NO
        c.src in ON_ROAD || c.src == "pa-sf" -> Known.YES
        c.road < 0 -> Known.UNKNOWN
        // A USFS dispersed area is often a stretch of road or a big flat, mapped at its middle.
        c.src == "usfs" -> if (c.road <= 400) Known.YES else Known.UNKNOWN
        c.road <= 60 -> Known.YES
        c.road > 150 -> Known.NO
        else -> Known.UNKNOWN
    }

    /** Is it legal to sleep in a motor vehicle there? */
    fun vehicleOk(c: Camp): Known = when {
        c.src == "mine" -> Known.YES
        c.vehicle == "yes" -> Known.YES
        c.vehicle == "no" -> Known.NO
        c.src in ON_ROAD || c.src == "usfs" || c.src == "pa-sf" -> Known.YES
        else -> Known.UNKNOWN
    }

    /** Free to stay? */
    fun free(c: Camp): Known = when {
        c.src == "mine" -> Known.YES
        c.fee == "free" -> Known.YES
        c.fee == "paid" -> Known.NO
        c.src == "pa-sf" -> Known.NO
        c.src in ON_ROAD || c.src == "usfs" || c.src == "ny-dec" -> Known.YES
        else -> Known.UNKNOWN
    }

    fun allowed(c: Camp, r: Rules): Boolean =
        c.tier <= (if (r.verifiedOnly) 2 else 3) &&
            (!r.driveInOnly || driveIn(c) == Known.YES) &&
            (!r.vehicleOnly || vehicleOk(c) == Known.YES) &&
            (!r.freeOnly || free(c) == Known.YES)

    /** One line for a camp's card: what's known and what isn't. */
    fun summary(c: Camp): String = listOf(
        when (driveIn(c)) { Known.YES -> "car reaches the site"; Known.NO -> "walk-in"; Known.UNKNOWN -> "drive-in unconfirmed" },
        when (vehicleOk(c)) { Known.YES -> "sleeping in a vehicle OK"; Known.NO -> "no vehicle camping"; Known.UNKNOWN -> "vehicle camping unconfirmed" },
        when (free(c)) { Known.YES -> "free"; Known.NO -> "fee"; Known.UNKNOWN -> "fee unknown" },
    ).joinToString(" · ")
}
