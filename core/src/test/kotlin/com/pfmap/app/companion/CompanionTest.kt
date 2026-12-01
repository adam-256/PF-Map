package com.pfmap.app.companion

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** A stand-in model that plays back scripted turns and records what it was shown. */
class ScriptedModel(private val script: MutableList<(List<ChatMessage>) -> ModelTurn>, override val contextTokens: Int = 16000) : ChatModel {
    override val label = "scripted"
    val systems = ArrayList<String>()
    val seen = ArrayList<List<ChatMessage>>()
    override fun complete(system: String, messages: List<ChatMessage>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelTurn {
        systems += system; seen += messages.toList()
        val next = if (script.isEmpty()) ({ _: List<ChatMessage> -> ModelTurn("ok", emptyList()) }) else script.removeAt(0)
        return next(messages).also { if (it.text.isNotBlank()) onText(it.text) }
    }
}

private fun call(name: String, vararg args: Pair<String, Any>) = ToolCallRec("c-$name", name, buildJsonObject {
    for ((k, v) in args) when (v) { is Number -> put(k, JsonPrimitive(v)); else -> put(k, v.toString()) }
})

class CompanionTest {
    private val dir = Files.createTempDirectory("companion").toFile()

    @Test fun firstConversationNamesItAndLearnsAboutThem() {
        val model = ScriptedModel(mutableListOf(
            { _ -> ModelTurn("", listOf(call("set_identity", "name" to "Moss", "vibe" to "Quiet, nosy about rocks", "emoji" to "🪨"))) },
            { _ -> ModelTurn("", listOf(call("remember", "fact" to "Sleeps in a Subaru Outback; prefer flat spots", "scope" to "user"))) },
            { _ -> ModelTurn("Nice to meet you. I'm Moss.", emptyList()) },
        ))
        val c = Companion(Workspace(dir), model, tripTools = null)
        assertTrue(c.ws.bootstrapPending)
        val reply = c.send("Call yourself Moss. I sleep in my Outback.")
        assertEquals("Nice to meet you. I'm Moss.", reply.text)
        assertEquals("Moss", c.ws.name())
        assertFalse("bootstrap ends once named", c.ws.bootstrapPending)
        assertTrue(c.ws.directives().any { it.contains("Subaru Outback") })
        assertTrue("the first prompt carries the ritual", model.systems.first().contains("First conversation"))
        // Tool results went back to the model in order.
        assertEquals(listOf("user", "assistant", "tool", "assistant", "tool"), model.seen.last().map { it.role })
        // A new session reads the new memory.
        c.newSession()
        assertTrue(c.buildSystem().contains("Subaru Outback"))
        assertTrue(c.buildSystem().startsWith("You are Moss"))
    }

    @Test fun directivesReplaceInPlaceAndForgetRemoves() {
        val ws = Workspace(dir).also { it.seed() }
        ws.upsertDirective("Prefer camps with a view")
        ws.upsertDirective("Prefer DoorDash dinner shifts over lunch")
        ws.upsertDirective("Prefer camps with water nearby", replaces = "with a view")
        assertEquals(listOf("Prefer camps with water nearby", "Prefer DoorDash dinner shifts over lunch"), ws.directives())
        ws.appendMemory("Home base: Derry, NH")
        assertEquals(1, ws.forget("Derry"))
        assertFalse(ws.read("MEMORY.md").contains("Derry"))
    }

    @Test fun memorySearchFindsOldDays() {
        val ws = Workspace(dir).also { it.seed() }
        ws.appendDaily("2026-12-06", "16:10", "Kettle Creek Gorge was dripping with moss; found turkey tail fungi on a hemlock log")
        ws.appendDaily("2026-12-07", "20:00", "Camp at Shaggers Inn was noisy; trucks on the road all night")
        val hits = MemoryIndex(ws.dir, ws.searchable()).search("where did I see fungi?")
        assertEquals("memory/2026-12-06.md", hits.first().file)
        assertTrue(MemoryIndex(ws.dir, ws.searchable()).search("noisy camp").first().text.contains("Shaggers"))
    }

    @Test fun ratingsTeachTheTaste() {
        val ws = Workspace(dir).also { it.seed() }
        val c = Companion(ws, ScriptedModel(mutableListOf()), tripTools = null)
        val before = c.taste.taste().likes["rocks"] ?: 0.0
        c.taste.rate("2026-12-08", "Bilger's Rocks", 5, mapOf("rocks" to 1.0, "moss" to 0.45))
        c.taste.rate("2026-12-08", "Some Overlook", 1, mapOf("vista" to 1.0))
        val t = c.taste.taste()
        assertEquals(before + 0.15, t.likes["rocks"]!!, 1e-9)
        assertTrue((t.likes["vista"] ?: 0.0) < 0.5)
        assertEquals(listOf("Some Overlook"), c.taste.disliked())
        assertTrue(c.taste.describe().contains("Loved: Bilger's Rocks"))
    }

    @Test fun compactionFlushesMemoryThenSummarises() {
        var flushes = 0; var summaries = 0
        // Reacts to what it's asked: saves a fact on a memory flush, summarises when asked, else chats.
        val reactive: (List<ChatMessage>) -> ModelTurn = { msgs ->
            val last = msgs.last()
            when {
                last.role == "user" && last.text.startsWith("[Memory flush]") -> { flushes++
                    ModelTurn("", listOf(call("remember", "fact" to "Wants to see Pine Creek Gorge in spring", "scope" to "long_term"))) }
                last.role == "tool" && msgs.any { it.text.startsWith("[Memory flush]") } -> ModelTurn("DONE", emptyList())
                last.role == "user" && last.text.startsWith("Summarise") -> { summaries++; ModelTurn("They are wandering PA; want Pine Creek in spring.", emptyList()) }
                else -> ModelTurn("reply " + "x".repeat(200), emptyList())
            }
        }
        val model = ScriptedModel(MutableList(200) { reactive }, contextTokens = 2500)
        val c = Companion(Workspace(dir), model, tripTools = null)
        repeat(10) { c.send("message $it " + "y".repeat(300)) }
        assertTrue("compacted at least once", summaries >= 1 && flushes >= 1)
        assertTrue(c.ws.read("MEMORY.md").contains("Pine Creek Gorge in spring"))
        assertTrue(model.systems.last().contains("Earlier in this conversation"))
        assertTrue("history was cut", c.history().size < 20)
        assertEquals("the visible log keeps everything", 20, c.log().size)
        assertTrue("flush turns never reach the visible log", c.log().none { it.text.startsWith("[Memory flush]") })
    }

    @Test fun dreamingPromotesDurableNotes() {
        val ws = Workspace(dir).also { it.seed() }
        ws.appendDaily("2026-12-07", "20:00", "Said again they never want to camp near a highway")
        val model = ScriptedModel(mutableListOf(
            { msgs -> assertTrue(msgs.first().text.contains("never want to camp near a highway")); ModelTurn("", listOf(call("remember", "fact" to "Never camp within earshot of a highway", "scope" to "user"))) },
            { _ -> ModelTurn("Added: never camp near highways.", emptyList()) },
        ))
        val c = Companion(ws, model, tripTools = null)
        assertEquals("Added: never camp near highways.", c.dream())
        assertTrue(ws.directives().contains("Never camp within earshot of a highway"))
        assertTrue(ws.read("DREAMS.md").contains("never camp near highways"))
    }
}
