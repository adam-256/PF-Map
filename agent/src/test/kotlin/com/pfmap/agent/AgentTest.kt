package com.pfmap.agent

import com.pfmap.app.tools.Tools
import com.pfmap.app.trip.TripJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class AgentTest {
    private val home = Files.createTempDirectory("cw").toFile()
    private val engine = Engine(home, log = {}, liveEnabled = false)
    private val tools = Tools(engine)
    private val mcp = Mcp(tools, "test")

    private fun rpc(json: String): JsonObject? = mcp.handle(TripJson.parseToJsonElement(json).jsonObject)

    @Test fun speaksMcp() {
        val init = rpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")!!
        val r = init["result"]!!.jsonObject
        assertEquals("2025-06-18", r["protocolVersion"]!!.jsonPrimitive.content)
        assertTrue(r["instructions"]!!.jsonPrimitive.content.contains("compose_trip"))
        assertNull("notifications get no reply", rpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        val names = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")!!["result"]!!.jsonObject["tools"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue(names.containsAll(listOf("compose_trip", "export_calendar", "find_places", "find_camps", "find_gyms", "sun_times", "weather", "geocode")))
        val unknown = rpc("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"nope","arguments":{}}}""")!!
        assertEquals(-32602, unknown["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        val prompt = rpc("""{"jsonrpc":"2.0","id":4,"method":"prompts/get","params":{"name":"wander","arguments":{"request":"rocks please"}}}""")!!
        assertTrue(prompt.toString().contains("rocks please"))
    }

    @Test fun toolErrorsAreResultsNotCrashes() {
        val r = rpc("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"find_gyms","arguments":{}}}""")!!["result"]!!.jsonObject
        assertEquals(true, r["isError"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(r["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("near"))
    }

    @Test fun composesAndExportsACalendar() {
        // Allegheny National Forest: real camps and clubs from the repo's data folder.
        val intent = """{"intent":{"start":{"name":"Warren, PA","lat":41.8437,"lng":-79.1450},"end":{"name":"Ridgway, PA","lat":41.4201,"lng":-78.7286},
            "startDate":"2026-12-05","days":3,"maxDriveMin":200,"maxToGymMin":90,"campRadiusMin":60,"work":{"weeklyHours":35}},"weather":false}"""
        val res = tools.call("compose_trip", TripJson.parseToJsonElement(intent).jsonObject)
        assertFalse(res.text, res.isError)
        val id = (res.data as JsonObject)["tripId"]!!.jsonPrimitive.content
        assertTrue(res.text.contains("Day 1") && res.text.contains("Day 3"))
        val cal = tools.call("export_calendar", TripJson.parseToJsonElement("""{"tripId":"$id"}""").jsonObject)
        assertFalse(cal.text, cal.isError)
        val file = (cal.data as JsonObject)["file"]!!.jsonPrimitive.contentOrNull!!
        val ics = java.io.File(file).readText()
        assertTrue(ics.contains("X-WR-CALNAME:Cloud Wandering"))
        assertTrue(((cal.data as JsonObject)["events"] as JsonArray).size >= 6)
        // Exporting again replaces the trip rather than duplicating it.
        tools.call("export_calendar", TripJson.parseToJsonElement("""{"tripId":"$id"}""").jsonObject)
        assertEquals(ics.split("BEGIN:VEVENT").size, java.io.File(file).readText().split("BEGIN:VEVENT").size)
    }

    @Test fun importsYourOwnSpots() {
        val gpx = """<?xml version="1.0"?><gpx><wpt lat="41.30" lon="-77.90"><name>Quiet pull-off</name></wpt><wpt lat="41.31" lon="-77.91"><name>Gravel spot</name></wpt></gpx>"""
        val args = buildJsonObject { put("fileName", "mine.gpx"); put("content", gpx) }
        val r = tools.call("import_camps", args)
        assertFalse(r.text, r.isError)
        assertTrue(engine.tripData().camps.any { it.name == "Quiet pull-off" && it.src == "mine" })
    }
}
