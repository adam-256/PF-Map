package com.pfmap.app.companion

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** A tool call the model asked for. */
@Serializable
data class ToolCallRec(val id: String, val name: String, val arguments: JsonObject = JsonObject(emptyMap()))

/**
 * One entry of the companion's conversation. Provider-neutral: the on-device model and any future
 * cloud model render it into their own format.
 */
@Serializable
data class ChatMessage(
    /** user | assistant | tool */
    val role: String,
    val text: String = "",
    val toolCalls: List<ToolCallRec> = emptyList(),
    /** For tool results: which call this answers. */
    val toolCallId: String = "",
    val toolName: String = "",
    /** For user turns: the live context line (time, place, today's plan) the model saw with it. */
    val context: String = "",
    /** Companion-initiated (a check-in), not a reply. */
    val proactive: Boolean = false,
    val at: Long = 0,
) {
    /** Identity for "has the model already seen this?", ignoring timestamps. */
    val key: String get() = "$role|$text|$context|${toolCalls.joinToString { it.name + it.arguments }}|$toolCallId|$toolName"
}

data class ToolSpec(val name: String, val description: String, val inputSchema: JsonObject)

data class ModelTurn(val text: String, val toolCalls: List<ToolCallRec>)

/** A language model the companion can think with. Calls block; run them off the main thread. */
interface ChatModel {
    val label: String
    /** Context window in tokens (prompt + history + reply). */
    val contextTokens: Int
    /** True for small on-device models: fewer tools, shorter tool results, smaller memory budgets. */
    val compact: Boolean get() = true

    /**
     * Continue [messages] (which end with a user turn or tool results) under [system], with [tools]
     * available. Streams visible text through [onText].
     */
    fun complete(system: String, messages: List<ChatMessage>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelTurn

    fun cancel() {}
    fun close() {}
}
