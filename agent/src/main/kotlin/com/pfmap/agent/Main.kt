package com.pfmap.agent

import com.pfmap.app.tools.Tools
import com.pfmap.app.data.Http
import com.pfmap.app.trip.TripJson
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.PrintStream
import kotlin.system.exitProcess

const val VERSION = "1.0"

private const val USAGE = """cloud-wandering-agent — the Cloud Wandering planner as tools for AI agents

  mcp                       MCP server on stdin/stdout (Claude Desktop/Code, OpenClaw, any MCP client)
  serve [--port 8787] [--host 127.0.0.1] [--token T] [--public-url URL]
                            MCP over streamable HTTP at /mcp, REST at /api/{tool}, OpenAPI at /openapi.json,
                            calendar feeds at /cal/… (token also from CW_TOKEN)
  call <tool> [JSON | @file] [--json]
                            Run one tool and print the result
  tools                     List the tools
  refresh                   Download the newest club, camp and place lists
  build-places …            Build the places catalog from OpenStreetMap extracts (CI)

  --home DIR                Where data, caches, trips and calendars live (default ~/.cloud-wandering, or CW_HOME)
"""

fun main(argv: Array<String>) {
    val args = argv.toMutableList()
    val homeIdx = args.indexOf("--home")
    val home = if (homeIdx >= 0 && homeIdx + 1 < args.size) File(args[homeIdx + 1]).also { args.removeAt(homeIdx); args.removeAt(homeIdx) } else Engine.defaultHome()
    Http.userAgent = "CloudWandering-agent/$VERSION (+https://github.com/adam-256/pf-map)"
    when (args.firstOrNull()) {
        "build-places" -> BuildPlaces.run(args.drop(1))
        "mcp" -> stdio(home)
        "serve" -> serve(home, args.drop(1))
        "call" -> call(home, args.drop(1))
        "tools" -> Tools(Engine(home, log = {})).all.forEach { println("${it.name.padEnd(16)} ${it.title}") }
        "refresh" -> println(Engine(home).refresh())
        null, "-h", "--help", "help" -> print(USAGE)
        else -> { System.err.print(USAGE); exitProcess(2) }
    }
}

/** Refresh stale data in the background so the first answer isn't held up. */
private fun refreshIfStale(engine: Engine) {
    val f = File(engine.home, "camps.json")
    if (System.getenv("CW_NO_REFRESH") == "1") return
    if (f.isFile && System.currentTimeMillis() - f.lastModified() < 7L * 86_400_000L) return
    Thread { runCatching { System.err.println(engine.refresh()) } }.apply { isDaemon = true }.start()
}

private fun stdio(home: File) {
    // stdout belongs to the protocol: anything else goes to stderr.
    val protocolOut = PrintStream(System.out, true, "UTF-8")
    System.setOut(System.err)
    val engine = Engine(home)
    refreshIfStale(engine)
    val mcp = Mcp(Tools(engine), VERSION)
    val reader = System.`in`.bufferedReader(Charsets.UTF_8)
    while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue
        val el = runCatching { TripJson.parseToJsonElement(line) }.getOrNull()
        val out = if (el == null) mcp.error(kotlinx.serialization.json.JsonNull, -32700, "Parse error") else mcp.handleAny(el)
        if (out != null) { protocolOut.println(out.toString()); protocolOut.flush() }
    }
    engine.saveRoutes()
}

private fun serve(home: File, a: List<String>) {
    fun opt(k: String) = a.indexOf(k).takeIf { it >= 0 && it + 1 < a.size }?.let { a[it + 1] }
    val port = (opt("--port") ?: System.getenv("PORT") ?: "8787").toInt()
    val host = opt("--host") ?: System.getenv("CW_HOST") ?: "127.0.0.1"
    val token = opt("--token") ?: System.getenv("CW_TOKEN")
    val publicUrl = opt("--public-url") ?: System.getenv("CW_PUBLIC_URL") ?: ""
    val local = host == "127.0.0.1" || host == "localhost" || host == "::1"
    if (!local && token.isNullOrBlank() && "--insecure" !in a) {
        System.err.println("Refusing to listen on $host without a token. Pass --token (or CW_TOKEN), or --insecure if something in front of it handles auth.")
        exitProcess(2)
    }
    val engine = Engine(home)
    engine.publicUrl = publicUrl
    refreshIfStale(engine)
    val tools = Tools(engine)
    Server(engine, tools, Mcp(tools, VERSION), host, port, token?.ifBlank { null }).start()
    Runtime.getRuntime().addShutdownHook(Thread { engine.saveRoutes() })
    System.err.println("Cloud Wandering agent on http://$host:$port  (MCP: /mcp | REST: /api/{tool} | OpenAPI: /openapi.json)" +
        (if (token != null) " | token required" else "") + (if (publicUrl.isNotBlank()) " | public at $publicUrl" else ""))
    System.err.println("Calendar feeds: ${engine.feedUrl("Cloud Wandering") ?: "set --public-url to get subscribable feed URLs"}")
}

private fun call(home: File, a: List<String>) {
    val name = a.firstOrNull() ?: run { System.err.println("call <tool> [JSON | @file] [--json]"); exitProcess(2) }
    val raw = a.drop(1).firstOrNull { it != "--json" } ?: "{}"
    val text = if (raw.startsWith("@")) File(raw.drop(1)).readText() else raw
    val args = TripJson.parseToJsonElement(text) as? JsonObject ?: run { System.err.println("Arguments must be a JSON object"); exitProcess(2) }
    val engine = Engine(home)
    val r = Tools(engine).call(name, args)
    engine.saveRoutes()
    if ("--json" in a) println(r.data?.toString() ?: "null") else println(r.text)
    if (r.isError) exitProcess(1)
}
