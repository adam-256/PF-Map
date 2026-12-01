package com.pfmap.app.companion

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Gemma 4 (or any .litertlm model) on the phone through Google's LiteRT-LM runtime. The conversation
 * keeps its KV cache between turns: as long as the companion's history only grows and its session
 * prompt stays the same, only the new message is processed; otherwise the conversation is rebuilt
 * from the history.
 */
class LiteRtModel(
    private val modelPath: String,
    private val cacheDir: String,
    override val label: String,
    contextTokens: Int = 16_384,
    /** "gpu" (default; Pixel 10's GPU), "cpu", or "npu" for models compiled for the Tensor NPU. */
    private val backend: String = "gpu",
) : ChatModel {
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var convSystem: String? = null
    private var convTools: List<String> = emptyList()
    /** What the conversation has already processed (by message key). */
    private var seen: List<String> = emptyList()
    var backendInUse: String = ""; private set
    /** The window actually allocated (smaller than asked if the phone couldn't fit it). */
    override var contextTokens: Int = contextTokens; private set

    /** Loads the model; falls back to the CPU if the GPU path fails. Takes several seconds. */
    @Synchronized
    fun load() {
        if (engine != null) return
        val order = when (backend) { "cpu" -> listOf("cpu"); "npu" -> listOf("npu", "gpu", "cpu"); else -> listOf("gpu", "cpu") }
        var last: Throwable? = null
        for (b in order) for (window in listOf(contextTokens, contextTokens / 2, 8_192).distinct().filter { it <= contextTokens }) {
            try {
                val be: Backend = when (b) { "cpu" -> Backend.CPU(); "npu" -> Backend.NPU(); else -> Backend.GPU() }
                val e = Engine(EngineConfig(modelPath = modelPath, backend = be, maxNumTokens = window, cacheDir = cacheDir))
                e.initialize()
                engine = e
                backendInUse = b
                contextTokens = window
                return
            } catch (t: Throwable) {
                last = t
            }
        }
        throw IllegalStateException("Couldn't load the model: ${last?.message}", last)
    }

    private class SpecTool(private val spec: ToolSpec) : OpenApiTool {
        override fun getToolDescriptionJsonString(): String = buildJsonObject {
            put("name", spec.name); put("description", spec.description); put("parameters", spec.inputSchema)
        }.toString()
        // Never called: automatic tool calling is off, the companion runs tools itself.
        override fun execute(paramsJsonString: String): String = "{}"
    }

    private fun render(m: ChatMessage): String = if (m.context.isNotBlank()) "${m.context}\n${m.text}" else m.text

    private fun toLite(m: ChatMessage): Message = when (m.role) {
        "user" -> Message.user(render(m))
        "tool" -> Message.tool(Contents.of(listOf(Content.ToolResponse(m.toolName, mapOf("result" to m.text)))))
        else -> Message.model(Contents.of(m.text.ifBlank { " " }), m.toolCalls.map { ToolCall(it.name, plain(it.arguments) as Map<String, Any?>) }, emptyMap())
    }

    @Synchronized
    override fun complete(system: String, messages: List<ChatMessage>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelTurn {
        val e = engine ?: run { load(); engine!! }
        // The new part: trailing tool results, or the last user message.
        var split = messages.size - 1
        while (split > 0 && messages[split].role == "tool") split--
        if (messages[split].role != "user" && messages[split].role != "tool") split++
        if (messages.getOrNull(split)?.role == "assistant") split++
        val prior = messages.subList(0, split)
        val pending = messages.subList(split, messages.size)
        val keys = prior.map { it.key }
        val toolNames = tools.map { it.name }
        val reusable = conversation != null && convSystem == system && convTools == toolNames && keys == seen
        if (!reusable) {
            conversation?.close()
            conversation = e.createConversation(ConversationConfig(
                systemInstruction = Contents.of(system),
                initialMessages = prior.map { toLite(it) },
                tools = tools.map { tool(SpecTool(it)) },
                samplerConfig = SamplerConfig(64, 0.95, 0.7, 0),
                automaticToolCalling = false,
            ))
            convSystem = system
            convTools = toolNames
        }
        val conv = conversation!!
        val msg = if (pending.isNotEmpty() && pending.all { it.role == "tool" }) {
            Message.tool(Contents.of(pending.map { Content.ToolResponse(it.toolName, mapOf("result" to it.text)) }))
        } else toLite(pending.lastOrNull() ?: messages.last())

        val text = StringBuilder()
        val calls = ArrayList<ToolCallRec>()
        runBlocking {
            conv.sendMessageAsync(msg).collect { chunk ->
                val piece = chunk.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                if (piece.isNotEmpty()) {
                    // Chunks are deltas; tolerate a runtime that sends the whole text so far.
                    val delta = if (text.isNotEmpty() && piece.startsWith(text)) piece.substring(text.length) else piece
                    if (delta.isNotEmpty()) { text.append(delta); onText(delta) }
                }
                for (c in chunk.toolCalls) calls += ToolCallRec("call-${System.nanoTime()}-${calls.size}", c.name, json(c.arguments) as JsonObject)
            }
        }
        val turn = ModelTurn(text.toString(), calls)
        // The conversation has now seen everything up to and including this reply.
        seen = messages.map { it.key } + ChatMessage("assistant", turn.text.trim(), toolCalls = turn.toolCalls).key
        return turn
    }

    override fun cancel() { runCatching { conversation?.cancelProcess() } }

    @Synchronized
    override fun close() {
        runCatching { conversation?.close() }
        runCatching { engine?.close() }
        conversation = null; engine = null; seen = emptyList()
    }

    companion object {
        /** kotlinx JSON -> plain Kotlin values (for the runtime's tool-call maps). */
        fun plain(e: JsonElement): Any? = when (e) {
            is JsonNull -> null
            is JsonObject -> e.mapValues { plain(it.value) }
            is JsonArray -> e.map { plain(it) }
            is JsonPrimitive -> if (e.isString) e.content else e.booleanOrNull ?: e.longOrNull ?: e.doubleOrNull ?: e.content
        }

        /** Plain values (as the runtime parses tool-call arguments) -> kotlinx JSON. */
        fun json(v: Any?): JsonElement = when (v) {
            null -> JsonNull
            is JsonElement -> v
            is Map<*, *> -> JsonObject(v.entries.associate { it.key.toString() to json(it.value) })
            is List<*> -> JsonArray(v.map { json(it) })
            is Array<*> -> JsonArray(v.map { json(it) })
            is Number -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
    }
}
