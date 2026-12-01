package com.pfmap.app.trip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CampFactsTest {
    private fun camp(src: String, road: Int, fee: String = "", vehicle: String = "", access: String = "", tier: Int = 3) =
        Camp("$src-$road", "x", 41.0, -78.0, tier = tier, src = src, road = road, fee = fee, vehicle = vehicle, access = access)

    @Test fun pennsylvaniaStateForestSitesAreDriveInButNotFree() {
        val pa = camp("pa-sf", 20, tier = 1)
        assertEquals(Known.YES, CampFacts.driveIn(pa))
        assertEquals(Known.YES, CampFacts.vehicleOk(pa))
        assertEquals(Known.NO, CampFacts.free(pa))
        assertFalse(CampFacts.allowed(pa, Rules()))
        assertTrue(CampFacts.allowed(pa, Rules(freeOnly = false)))
    }

    @Test fun nationalForestRoadSpotsPassEveryFilter() {
        assertTrue(CampFacts.allowed(camp("fs-road", 900), Rules()))
        assertTrue(CampFacts.allowed(camp("blm", 10), Rules()))
    }

    @Test fun walkInAndUnknownSitesAreDroppedWhenFiltersAreOn() {
        val far = camp("osm", 400)
        assertEquals(Known.NO, CampFacts.driveIn(far))
        assertFalse(CampFacts.allowed(far, Rules(vehicleOnly = false, freeOnly = false)))
        val near = camp("osm", 20)
        assertEquals(Known.YES, CampFacts.driveIn(near))
        // Nothing says vehicle camping is legal there, or that it's free.
        assertFalse(CampFacts.allowed(near, Rules()))
        assertTrue(CampFacts.allowed(camp("osm", 20, fee = "free", vehicle = "yes"), Rules()))
        assertTrue(CampFacts.allowed(near, Rules(driveInOnly = true, vehicleOnly = false, freeOnly = false)))
        assertEquals(Known.NO, CampFacts.driveIn(camp("osm", 10, access = "walk")))
        val ny = camp("ny-dec", 30, fee = "free", tier = 2)
        assertEquals(Known.UNKNOWN, CampFacts.vehicleOk(ny))
        assertTrue(CampFacts.allowed(camp("ny-dec", 30, fee = "free", vehicle = "yes", access = "drive", tier = 2), Rules()))
    }

    @Test fun yourOwnSpotsAreTrusted() {
        assertTrue(CampFacts.allowed(camp("mine", -1, tier = 2), Rules()))
    }
}
