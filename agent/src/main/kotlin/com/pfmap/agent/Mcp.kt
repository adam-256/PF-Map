package com.pfmap.agent

import com.pfmap.app.tools.Tools
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Model Context Protocol over JSON-RPC 2.0: initialize, tools/list, tools/call, prompts/list,
 * prompts/get, ping. The same handler serves stdio and streamable HTTP.
 */
class Mcp(private val tools: Tools, private val version: String) {
    val instructions = """
        Cloud Wandering plans road trips that sleep at drive-in dispersed camps, start mornings at Planet Fitness and wander through places
        picked for the traveller's taste. Work with the person from broad wishes to a concrete intent, then a route:
        1. Listen for taste. Call `subjects` and turn what they love into taste.likes weights (rocky places -> rocks, summit, quarry; moss,
           lichen and fungi -> moss; fields -> fields; gorges -> gorge). Favourite places they name are references for taste, not destinations,
           unless they ask to go there.
           When they only know the mood, call `explore` and offer the best regions before fixing a route.
        2. Pin down the frame: start (geocode), end or heading, start date, days, daily drive limit, work hours per week, shower rules,
           recreation blocks. Look up any place they want to see with find_places(name=...) and put its id in mustSee.
        3. compose_trip with the intent. Show the plan as returned: every place, camp and club comes from the catalogs; never add places of
           your own or move coordinates. To change the plan, change the intent (taste, mustSee, avoid, overrides, days...) and compose again.
        4. export_calendar to put it on their calendar (default name "Cloud Wandering"). If you have your own Google Calendar tool, you can
           also write the returned events to it directly.
        Camping rules change; remind them to check closures and fire restrictions.
    """.trimIndent()

    private val prompts = listOf(
        Triple("wander", "Plan a wandering road trip from a loose description", "request"),
    )

    /** Handles one message; null for notifications (no response). */
    fun handle(msg: JsonObject): JsonObject? {
        val id = msg["id"]
        val method = msg["method"]?.jsonPrimitive?.contentOrNull
        if (method == null) return if (id != null) error(id, -32600, "Invalid request") else null
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        if (id == null || id is JsonNull) return null // notifications: initialized, cancelled, ...
        return try {
            when (method) {
                "initialize" -> result(id, buildJsonObject {
                    val asked = params["protocolVersion"]?.jsonPrimitive?.contentOrNull
                    put("protocolVersion", if (asked in SUPPORTED) asked!! else SUPPORTED.first())
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject { put("listChanged", false) })
                        put("prompts", buildJsonObject { put("listChanged", false) })
                    })
                    put("serverInfo", buildJsonObject { put("name", "cloud-wandering"); put("title", "Cloud Wandering"); put("version", version) })
                    put("instructions", instructions)
                })
                "ping" -> result(id, JsonObject(emptyMap()))
                "tools/list" -> result(id, buildJsonObject {
                    put("tools", buildJsonArray {
                        tools.all.forEach { t ->
                            add(buildJsonObject {
                                put("name", t.name); put("title", t.title); put("description", t.description); put("inputSchema", t.inputSchema)
                            })
                        }
                    })
                })
                "tools/call" -> {
                    val name = params["name"]?.jsonPrimitive?.contentOrNull ?: return error(id, -32602, "Missing tool name")
                    if (tools.byName(name) == null) return error(id, -32602, "Unknown tool: $name")
                    val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                    val r = tools.call(name, args)
                    result(id, buildJsonObject {
                        put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", r.text) }) })
                        r.data?.let { d -> put("structuredContent", if (d is JsonObject) d else buildJsonObject { put("result", d) }) }
                        put("isError", r.isError)
                    })
                }
                "prompts/list" -> result(id, buildJsonObject {
                    put("prompts", buildJsonArray {
                        prompts.forEach { (n, d, arg) ->
                            add(buildJsonObject {
                                put("name", n); put("description", d)
                                put("arguments", buildJsonArray { add(buildJsonObject { put("name", arg); put("description", "What they want, in their words"); put("required", true) }) })
                            })
                        }
                    })
                })
                "prompts/get" -> {
                    val req = (params["arguments"] as? JsonObject)?.get("request")?.jsonPrimitive?.contentOrNull.orEmpty()
                    result(id, buildJsonObject {
                        put("description", "Plan a wandering road trip")
                        put("messages", buildJsonArray {
                            add(buildJsonObject {
                                put("role", "user")
                                put("content", buildJsonObject { put("type", "text"); put("text", "$instructions\n\nThe request:\n$req\n\nAsk only what you can't infer, then compose the trip.") })
                            })
                        })
                    })
                }
                "resources/list" -> result(id, buildJsonObject { put("resources", JsonArray(emptyList())) })
                "resources/templates/list" -> result(id, buildJsonObject { put("resourceTemplates", JsonArray(emptyList())) })
                else -> error(id, -32601, "Method not found: $method")
            }
        } catch (e: Exception) {
            error(id, -32603, "Internal error: ${e.message}")
        }
    }

    /** A message or a batch; returns what to send back (null when nothing). */
    fun handleAny(el: JsonElement): JsonElement? = when (el) {
        is JsonObject -> handle(el)
        is JsonArray -> el.mapNotNull { (it as? JsonObject)?.let { o -> handle(o) } }.takeIf { it.isNotEmpty() }?.let { JsonArray(it) }
        else -> error(JsonNull, -32600, "Invalid request")
    }

    private fun result(id: JsonElement, r: JsonObject) = buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", r) }

    fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        put("error", buildJsonObject { put("code", code); put("message", message) })
    }

    companion object {
        val SUPPORTED = listOf("2025-06-18", "2025-11-25", "2025-03-26", "2024-11-05")
    }
}
