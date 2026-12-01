package com.pfmap.agent

import com.pfmap.app.tools.Tools
import com.pfmap.app.trip.TripJson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Streamable-HTTP MCP at /mcp (what Grok's remote MCP, OpenClaw's streamable-http servers and Claude's
 * connectors speak), a REST facade at /api/{tool} with /openapi.json (for GPT actions and plain HTTP
 * agents), and calendar feeds at /cal/{feed-token}/{name}.ics.
 */
class Server(
    private val engine: Engine,
    private val tools: Tools,
    private val mcp: Mcp,
    private val host: String,
    private val port: Int,
    private val token: String?,
) {
    private val loopback = runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)

    fun start(): HttpServer {
        val server = HttpServer.create(InetSocketAddress(host, port), 64)
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/") { ex -> runCatching { route(ex) }.onFailure { e -> runCatching { send(ex, 500, "application/json", err("Internal error: ${e.message}")) } } }
        server.start()
        return server
    }

    private fun route(ex: HttpExchange) {
        val path = ex.requestURI.path.trimEnd('/').ifEmpty { "/" }
        val method = ex.requestMethod.uppercase()
        cors(ex)
        if (method == "OPTIONS") { send(ex, 204, "text/plain", ""); return }
        // Local servers refuse other websites' pages (DNS rebinding); public ones rely on the token.
        val origin = ex.requestHeaders.getFirst("Origin")
        if (loopback && origin != null && !Regex("^https?://(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?$").matches(origin)) {
            send(ex, 403, "application/json", err("Origin not allowed")); return
        }
        when {
            path == "/" -> send(ex, 200, "text/plain; charset=utf-8", help())
            path == "/health" -> send(ex, 200, "application/json", buildJsonObject { put("ok", true); put("data", engine.dataNote) }.toString())
            path == "/openapi.json" -> send(ex, 200, "application/json", openApi().toString())
            path.startsWith("/cal/") -> calendar(ex, path)
            path == "/mcp" -> {
                if (!authorized(ex)) return unauthorized(ex)
                when (method) {
                    "POST" -> mcpPost(ex)
                    "DELETE" -> send(ex, 200, "application/json", "{}")
                    else -> { ex.responseHeaders.add("Allow", "POST, DELETE"); send(ex, 405, "application/json", err("This server doesn't open a server-to-client stream; POST requests.")) }
                }
            }
            path == "/api/tools" -> {
                if (!authorized(ex)) return unauthorized(ex)
                send(ex, 200, "application/json", buildJsonArray { tools.all.forEach { t -> add(buildJsonObject { put("name", t.name); put("description", t.description); put("inputSchema", t.inputSchema) }) } }.toString())
            }
            path.startsWith("/api/") && method == "POST" -> {
                if (!authorized(ex)) return unauthorized(ex)
                val name = path.removePrefix("/api/")
                if (tools.byName(name) == null) { send(ex, 404, "application/json", err("Unknown tool $name")); return }
                val body = ex.requestBody.readBytes().toString(Charsets.UTF_8).ifBlank { "{}" }
                val args = runCatching { TripJson.parseToJsonElement(body) as JsonObject }.getOrNull() ?: run { send(ex, 400, "application/json", err("Body must be a JSON object")); return }
                val r = tools.call(name, args)
                send(ex, if (r.isError) 422 else 200, "application/json", buildJsonObject {
                    put("text", r.text); put("isError", r.isError); r.data?.let { put("data", it) }
                }.toString())
            }
            else -> send(ex, 404, "application/json", err("Not found"))
        }
    }

    private fun mcpPost(ex: HttpExchange) {
        val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        val el: JsonElement = runCatching { TripJson.parseToJsonElement(body) }.getOrElse {
            send(ex, 400, "application/json", mcp.error(kotlinx.serialization.json.JsonNull, -32700, "Parse error").toString()); return
        }
        val isInit = (el as? JsonObject)?.get("method")?.let { (it as? JsonPrimitive)?.content } == "initialize"
        val out = mcp.handleAny(el)
        if (isInit) ex.responseHeaders.add("Mcp-Session-Id", ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) })
        if (out == null) send(ex, 202, "application/json", "") else send(ex, 200, "application/json", out.toString())
    }

    private fun calendar(ex: HttpExchange, path: String) {
        val parts = path.removePrefix("/cal/").split('/')
        if (parts.size != 2 || !constantEq(parts[0], engine.feedToken)) { send(ex, 404, "text/plain", "Not found"); return }
        val slug = URLDecoder.decode(parts[1], "UTF-8").removeSuffix(".ics")
        val f = engine.calendarFile(slug) ?: run { send(ex, 404, "text/plain", "No such calendar"); return }
        send(ex, 200, "text/calendar; charset=utf-8", f.readText())
    }

    private fun authorized(ex: HttpExchange): Boolean {
        val t = token ?: return true
        val h = ex.requestHeaders
        val bearer = h.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
        val key = h.getFirst("X-Api-Key")?.trim()
        val q = ex.requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("key=") }?.removePrefix("key=")?.let { URLDecoder.decode(it, "UTF-8") }
        return listOfNotNull(bearer, key, q).any { constantEq(it, t) }
    }

    private fun unauthorized(ex: HttpExchange) {
        ex.responseHeaders.add("WWW-Authenticate", "Bearer")
        send(ex, 401, "application/json", err("Missing or wrong token (Authorization: Bearer …, X-Api-Key, or ?key=)"))
    }

    private fun constantEq(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun cors(ex: HttpExchange) {
        val h = ex.responseHeaders
        h.add("Access-Control-Allow-Origin", if (loopback) "http://localhost" else "*")
        h.add("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Api-Key, Mcp-Session-Id, Mcp-Protocol-Version")
        h.add("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        h.add("Access-Control-Expose-Headers", "Mcp-Session-Id")
    }

    private fun send(ex: HttpExchange, code: Int, type: String, body: String) {
        val bytes = body.toByteArray()
        ex.responseHeaders.set("Content-Type", type)
        if (code == 204 || code == 202 && bytes.isEmpty()) ex.sendResponseHeaders(code, -1)
        else { ex.sendResponseHeaders(code, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) } }
        ex.close()
    }

    private fun err(m: String) = buildJsonObject { put("error", m) }.toString()

    private fun help() = """
        Cloud Wandering agent server
        MCP (streamable HTTP):  POST /mcp
        REST:                   POST /api/{tool}   (list: GET /api/tools, schema: GET /openapi.json)
        Calendar feeds:         GET /cal/{feed-token}/{calendar}.ics
        Data: ${engine.dataNote}
    """.trimIndent()

    fun openApi(): JsonObject = buildJsonObject {
        put("openapi", "3.1.0")
        put("info", buildJsonObject {
            put("title", "Cloud Wandering")
            put("version", "1")
            put("description", mcp.instructions)
        })
        put("servers", buildJsonArray { add(buildJsonObject { put("url", engine.publicUrl.ifBlank { "http://$host:$port" }) }) })
        put("components", buildJsonObject {
            put("securitySchemes", buildJsonObject { put("bearer", buildJsonObject { put("type", "http"); put("scheme", "bearer") }) })
            put("schemas", buildJsonObject {
                put("ToolResult", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("text", buildJsonObject { put("type", "string"); put("description", "Readable result") })
                        put("isError", buildJsonObject { put("type", "boolean") })
                        put("data", buildJsonObject { put("description", "The same result as structured JSON") })
                    })
                })
            })
        })
        if (token != null) put("security", buildJsonArray { add(buildJsonObject { put("bearer", JsonArray(emptyList())) }) })
        put("paths", buildJsonObject {
            for (t in tools.all) put("/api/${t.name}", buildJsonObject {
                put("post", buildJsonObject {
                    put("operationId", t.name)
                    put("summary", t.title)
                    put("description", t.description.take(300))
                    put("requestBody", buildJsonObject {
                        put("required", true)
                        put("content", buildJsonObject { put("application/json", buildJsonObject { put("schema", t.inputSchema) }) })
                    })
                    put("responses", buildJsonObject {
                        put("200", buildJsonObject {
                            put("description", "Result")
                            put("content", buildJsonObject { put("application/json", buildJsonObject { put("schema", buildJsonObject { put("\$ref", "#/components/schemas/ToolResult") }) }) })
                        })
                    })
                })
            })
        })
    }
}
