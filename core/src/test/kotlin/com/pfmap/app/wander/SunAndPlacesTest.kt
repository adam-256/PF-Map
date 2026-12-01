package com.pfmap.app.wander

import com.pfmap.app.trip.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs

class SunAndPlacesTest {
    private fun near(expected: String, actual: Int, tol: Int = 3) {
        val e = Clock.parse(expected)!!
        assertTrue("expected ~$expected, got ${Clock.fmt(actual)}", abs(e - actual) <= tol)
    }

    @Test fun londonSolsticesMatchAlmanac() {
        // Greenwich: 21 Jun sunrise 04:43 BST, sunset 21:21 BST; 21 Dec sunrise 08:04 GMT, sunset 15:53 GMT.
        val june = Sun.day("2026-06-21", 51.4779, -0.0015, "Europe/London")
        near("04:43", june.sunrise); near("21:21", june.sunset)
        val dec = Sun.day("2026-12-21", 51.4779, -0.0015, "Europe/London")
        near("08:04", dec.sunrise); near("15:53", dec.sunset)
    }

    @Test fun newYorkEarlyDecember() {
        // NYC, 1 Dec: sunrise ~07:01, sunset ~16:29 EST.
        val d = Sun.day("2026-12-01", 40.7128, -74.0060, "America/New_York")
        near("07:01", d.sunrise, 4); near("16:29", d.sunset, 4)
        assertTrue(d.goldenMorning.start < d.sunrise && d.goldenMorning.end > d.sunrise)
        assertTrue(d.blueEvening.start >= d.goldenEvening.end)
        assertTrue(d.civilDawn < d.goldenMorning.start)
    }

    @Test fun zonesSplitStatesAndConvertTimes() {
        assertEquals("America/New_York", Zones.forState("PA", 41.0, -78.6))
        assertEquals("America/Denver", Zones.forState("TX", 31.8, -106.4)) // El Paso
        assertEquals("America/Chicago", Zones.forState("TX", 29.4, -98.5))
        assertEquals("America/Chicago", Zones.forState("FL", 30.4, -87.2)) // Pensacola
        // 09:00 EST on 1 Dec 2026 is 14:00 UTC.
        assertEquals(1796133600000L, Zones.toUtcMillis("2026-12-01", 9 * 60, "America/New_York"))
    }

    @Test fun classifierFindsTheRightSubjects() {
        val bilger = Subjects.classify(mapOf("name" to "Bilger's Rocks", "leisure" to "park"))
        assertTrue((bilger["rocks"] ?: 0.0) >= 0.8)
        assertTrue((bilger["moss"] ?: 0.0) > 0.0)
        val falls = Subjects.classify(mapOf("name" to "Adams Falls", "waterway" to "waterfall"))
        assertEquals(1.0, falls["waterfall"]!!, 0.0)
        val glen = Subjects.classify(mapOf("name" to "Ricketts Glen State Park", "leisure" to "park"))
        assertTrue((glen["gorge"] ?: 0.0) >= 0.8)
        val hemlocks = Subjects.classify(mapOf("name" to "Snyder-Middleswarth Natural Area", "boundary" to "protected_area"))
        assertTrue((hemlocks["moss"] ?: 0.0) >= 0.8)
        val boulders = Subjects.classify(mapOf("name" to "Hickory Run Boulder Field", "natural" to "blockfield"))
        assertEquals(1.0, boulders["rocks"]!!, 0.0)
        assertFalse("a boulder field is not a meadow", boulders.containsKey("fields"))
        // Working quarries, private land and city parks are not places.
        assertTrue(Subjects.classify(mapOf("name" to "Big Gravel Pit", "landuse" to "quarry")).isEmpty())
        assertTrue(Subjects.classify(mapOf("name" to "Secret Rocks", "natural" to "bare_rock", "access" to "private")).isEmpty())
        assertTrue(Subjects.classify(mapOf("name" to "Joe Smith Park", "leisure" to "park")).isEmpty())
        assertTrue(Subjects.classify(mapOf("name" to "Glen Richey Fireman's Recreational Park", "leisure" to "park")).isEmpty())
        assertTrue(Subjects.classify(mapOf("name" to "Hemlock Ave Park", "leisure" to "park")).isEmpty())
        assertTrue(Subjects.classify(mapOf("name" to "Bowman Field", "leisure" to "park")).isEmpty())
        assertTrue((Subjects.classify(mapOf("name" to "Big Meadows", "natural" to "grassland"))["fields"] ?: 0.0) >= 0.9)
        assertTrue(Subjects.classify(mapOf("name" to "Hemlock Glen", "leisure" to "nature_reserve")).isNotEmpty())
        val quarry = Subjects.classify(mapOf("name" to "Settlement Quarry Preserve", "leisure" to "nature_reserve"))
        assertEquals(1.0, quarry["quarry"]!!, 0.0)
    }

    @Test fun tasteRanksRocksAndMossOverPlainViews() {
        val taste = Taste(likes = mapOf("rocks" to 1.0, "moss" to 1.0, "gorge" to 0.8, "fields" to 0.6, "vista" to 0.2), gems = 0.6)
        val rocks = Place("osm:n1", "Bilger's Rocks", 41.0, -78.6, "rock formation", mapOf("rocks" to 1.0, "moss" to 0.45), fame = 1, quality = 0.55)
        val view = Place("osm:n2", "Some Overlook", 41.0, -78.5, "viewpoint", mapOf("vista" to 1.0), quality = 0.25)
        val ranked = Ranking.rank(listOf(view, rocks), taste)
        assertEquals("Bilger's Rocks", ranked.first().place.name)
        assertTrue(ranked.first().hiddenGem)
    }

    @Test fun geojsonseqRoundTripsThroughTheCatalogFile() {
        val seq = "\u001e{\"type\":\"Feature\",\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[-78.6,40.9],[-78.5,40.9],[-78.5,41.1],[-78.6,40.9]]]}," +
            "\"properties\":{\"@type\":\"way\",\"@id\":42,\"name\":\"Glen Gorge\",\"natural\":\"gorge\"}}\n"
        val raw = ArrayList<RawFeature>()
        PlacesIO.readGeojsonseq(ByteArrayInputStream(seq.toByteArray())) { raw += it }
        assertEquals("osm:w42", raw.single().id)
        assertEquals(41.0, raw.single().lat, 1e-9)
        val places = raw.mapNotNull { PlaceBuilder.fromFeature(it) }
        val f = File.createTempFile("places", ".json.gz")
        PlacesIO.write(f, PlacesFile("v", "2026-11-30", count = places.size, places = places))
        val back = PlacesIO.read(f)
        assertEquals(places, back.places)
        val cat = IndexedCatalog(back.places)
        assertEquals(1, cat.along(listOf(LatLng(40.9, -78.9), LatLng(41.1, -78.3)), 10.0).size)
        assertEquals(0, cat.along(listOf(LatLng(43.0, -75.0)), 10.0).size)
        assertEquals("Glen Gorge", cat.named("glen", LatLng(41.0, -78.5), 30.0).single().name)
        f.delete()
    }

    @Test fun openingHoursGiveADailyWindow() {
        val h = "Mo-Th 05:00-23:00; Fr 05:00-21:00; Sa-Su 07:00-19:00"
        assertEquals(300..1380, OpeningHours.window(h, 0))
        assertEquals(300..1260, OpeningHours.window(h, 4))
        assertEquals(420..1140, OpeningHours.window(h, 6))
        assertEquals(0..1440, OpeningHours.window("24/7", 2))
        assertEquals(0..1440, OpeningHours.window("Mo-Th 00:00-11:59; Fr 00:00-21:00", 1))
        assertEquals(null, OpeningHours.window("", 1))
        assertEquals(null, OpeningHours.window("Mo-Fr 06:00-22:00; Sa off", 5))
    }
}
