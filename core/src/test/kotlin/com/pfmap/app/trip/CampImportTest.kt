package com.pfmap.app.trip

import org.junit.Assert.assertEquals
import org.junit.Test

class CampImportTest {
    @Test fun gpx() {
        val gpx = """<?xml version="1.0"?><gpx version="1.1" xmlns="http://www.topografix.com/GPX/1/1">
            <wpt lat="35.06" lon="-106.37"><name>Sandia pullout</name><desc>Flat, quiet</desc><type>Wild Camping</type></wpt>
            <wpt lat="35.10" lon="-106.40"><name>Gas</name><type>Fuel Station</type></wpt>
            <wpt lat="34.90" lon="-106.60"><name>No type</name></wpt></gpx>"""
        val c = CampImport.parse("spots.gpx", gpx)
        assertEquals(listOf("Sandia pullout", "No type"), c.map { it.name })
        assertEquals("mine", c[0].src)
        assertEquals("Flat, quiet", c[0].note)
    }

    @Test fun kml() {
        val kml = """<kml><Document><Placemark><name>Forest road spot</name>
            <Point><coordinates>-79.05,41.36,0</coordinates></Point></Placemark></Document></kml>"""
        val c = CampImport.parse("x.kml", kml)
        assertEquals(41.36, c[0].lat, 1e-9)
        assertEquals(-79.05, c[0].lng, 1e-9)
    }

    @Test fun csvWithCategories() {
        val csv = "Location,Name,Category,Description,Latitude,Longitude\n" +
            "\"Somewhere, NM\",BLM spot,Wild Camping,\"Big, flat \"\"pad\"\"\",35.2,-106.9\n" +
            "x,Shell,Fuel Station,,35.3,-106.8\n" +
            "x,Campground,Established Campground,,35.4,-106.7\n"
        val c = CampImport.parse("places.csv", csv)
        assertEquals(listOf("BLM spot", "Campground"), c.map { it.name })
        assertEquals("Big, flat \"pad\"", c[0].note)
    }
}
