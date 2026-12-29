package org.ninelym.layla.cognition

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.chat.MessageState
import org.ninelym.layla.memory.MemoryEntry
import java.net.HttpURLConnection
import java.net.URL

/** Chat and memories become atoms/links, deletions are reflected, and the state persists. */
class CognitionServiceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun service(file: java.io.File = folder.root.resolve("engine.json")) = CognitionService(file)

    private fun message(id: String, conv: String, role: MessageRole, text: String, state: MessageState = MessageState.SENT) =
        Message(id, conv, role, text, timestamp = id.hashCode().toLong(), state = state)

    private fun conversation(id: String, vararg messages: Message) =
        Conversation(id, "Trip to $id", createdAt = 1L, messages = messages.toList())

    private fun memory(id: String, text: String) =
        MemoryEntry(id, text, null, null, emptyList(), 1L, 1L, null, 0, null)

    private val trip = conversation(
        "c1",
        message("u1", "c1", MessageRole.USER, "Which train goes from Lisbon to Porto? Lisbon trains are confusing."),
        message("a1", "c1", MessageRole.ASSISTANT, "The Alfa Pendular train runs from Lisbon to Porto in about three hours.")
    )

    @Test
    fun `the engine's time crystal paces attention and is exposed`(): Unit = runBlocking {
        val cognition = service()
        cognition.syncConversations(listOf(trip))
        val before = cognition.timeCrystal()
        assertEquals("deep tree echo agent", before.context)
        assertEquals(listOf(3, 4, 3, 3), before.structure)
        assertEquals(1_716_000L, before.cycleLengthMs)
        // The app turns the rhythm modulation on
        assertTrue(before.attentionModulation)
        assertTrue(before.attentionGain in 0.5..1.5)
        assertEquals(6, before.universal.size)

        Thread.sleep(10)
        cognition.runAttentionCycle()
        val gain = cognition.status.value.lastCycleGain
        assertTrue(gain in 0.5f..1.5f)
        val after = cognition.timeCrystal()
        assertTrue(after.timeSeconds > before.timeSeconds)

        val plain = CognitionService(folder.root.resolve("plain.json"), timeCrystalModulation = false)
        assertFalse(plain.timeCrystal().attentionModulation)
        plain.runAttentionCycle()
        assertEquals(1f, plain.status.value.lastCycleGain, 0f)
    }

    @Test
    fun `an exchange becomes message, conversation and concept atoms with links`(): Unit = runBlocking {
        val cognition = service()
        val report = cognition.syncConversations(listOf(trip))
        assertTrue(report.changed)

        val ids = cognition.searchAtoms("").map { it.id }.toSet()
        assertTrue(ids.containsAll(listOf("conv:c1", "msg:u1", "msg:a1", "concept:lisbon", "concept:porto", "concept:train")))
        val reply = cognition.searchAtoms("msg:a1").single()
        assertEquals(AtomType.EVALUATION, reply.type)
        assertTrue(reply.name.startsWith("assistant: The Alfa Pendular"))

        val links = cognition.linksOf("msg:a1")
        assertTrue(links.any { it.label == "answers" && it.outgoing && it.others.single().id == "msg:u1" })
        assertTrue(links.any { it.label == "in" && it.others.single().id == "conv:c1" })
        assertTrue(links.any { it.label == "mentions" && it.others.single().id == "concept:pendular" })

        // A concept mentioned by both messages was stimulated: its STI rose above the starting 0.5
        assertTrue(cognition.searchAtoms("concept:lisbon").single().sti > 0.5f)
        // Running the same sync again changes nothing
        assertFalse(cognition.syncConversations(listOf(trip)).changed)
    }

    @Test
    fun `unfinished messages wait until they are sent`(): Unit = runBlocking {
        val cognition = service()
        val pending = conversation("c2", message("u2", "c2", MessageRole.USER, "hello there"),
            message("a2", "c2", MessageRole.ASSISTANT, "", MessageState.GENERATING))
        cognition.syncConversations(listOf(pending))
        assertTrue(cognition.searchAtoms("msg:a2").isEmpty())
        cognition.syncConversations(listOf(conversation("c2", message("u2", "c2", MessageRole.USER, "hello there"),
            message("a2", "c2", MessageRole.ASSISTANT, "General Kenobi"))))
        assertEquals(1, cognition.searchAtoms("msg:a2").size)
    }

    @Test
    fun `deleted conversations and their exclusive concepts leave the engine`(): Unit = runBlocking {
        val cognition = service()
        cognition.syncConversations(listOf(trip))
        cognition.syncMemories(listOf(memory("m1", "Porto has the best pastries")))
        val report = cognition.syncConversations(emptyList())
        assertTrue(report.removedAtoms >= 3)
        val ids = cognition.searchAtoms("").map { it.id }.toSet()
        assertFalse(ids.any { it.startsWith("msg:") || it.startsWith("conv:") })
        assertFalse("only the deleted chat mentioned Lisbon", "concept:lisbon" in ids)
        assertTrue("the memory still mentions Porto", "concept:porto" in ids)
        // No link points at a removed atom, so the state still saves and restores
        cognition.save().getOrThrow()
        val restored = service()
        assertTrue(restored.restore().getOrThrow())
        assertEquals(ids, restored.searchAtoms("").map { it.id }.toSet())
    }

    @Test
    fun `an edited memory replaces its atom and mentions`(): Unit = runBlocking {
        val cognition = service()
        cognition.syncMemories(listOf(memory("m1", "My cat is called Biscuit")))
        cognition.syncMemories(listOf(memory("m1", "My dog is called Pepper")))
        val memoryAtoms = cognition.searchAtoms("memory:")
        assertEquals(1, memoryAtoms.size)
        assertTrue(memoryAtoms.single().name.contains("Pepper"))
        val ids = cognition.searchAtoms("").map { it.id }
        assertTrue("concept:pepper" in ids)
        assertFalse("concept:biscuit" in ids)
    }

    @Test
    fun `state survives a save and restore, and the first run has no state`(): Unit = runBlocking {
        val file = folder.root.resolve("state/engine.json")
        val first = service(file)
        assertFalse(first.restore().getOrThrow())
        first.syncConversations(listOf(trip))
        first.runAttentionCycle()
        val before = first.statistics()
        first.save().getOrThrow()
        assertNotNull(first.status.value.savedAt)

        val second = service(file)
        assertTrue(second.restore().getOrThrow())
        val after = second.statistics()
        assertEquals(before.atoms, after.atoms)
        assertEquals(before.links, after.links)
        assertEquals(first.searchAtoms("").map { it.id to it.sti }, second.searchAtoms("").map { it.id to it.sti })
        // Restored atoms are known, so syncing the same chat adds nothing
        assertFalse(second.syncConversations(listOf(trip)).changed)
    }

    @Test
    fun `a corrupt state file fails clearly`(): Unit = runBlocking {
        val file = folder.root.resolve("engine.json").apply { writeText("{not json") }
        val cognition = service(file)
        assertTrue(cognition.restore().isFailure)
        assertTrue(cognition.status.value.persistenceError!!.contains("could not be restored"))
    }

    @Test
    fun `statistics, introspection and phase 6 are measured from the graph`(): Unit = runBlocking {
        val cognition = service()
        cognition.syncConversations(listOf(trip))
        val stats = cognition.statistics()
        assertEquals(stats.atoms, stats.stiHistogram.sumOf { it.second })
        assertTrue(stats.topAtoms.zipWithNext().all { (a, b) -> a.sti >= b.sti })
        assertTrue(stats.typeDistribution.getValue(AtomType.EVALUATION) == 2)
        // Health is a percentage: a fraction such as 0.875 must not show as "0%".
        assertTrue("health ${stats.healthPercentage}", stats.healthPercentage > 1f && stats.healthPercentage <= 100f)
        val introspection = cognition.introspect()
        assertTrue(introspection.hypergraphComplexity >= 0f)
        val p6 = cognition.phase6Signature()
        assertTrue(p6.docs in 0f..1f && p6.functions in 0f..1f)
    }

    @Test
    fun `mesh api serves the engine on loopback and stops`(): Unit = runBlocking {
        val cognition = service()
        cognition.syncConversations(listOf(trip))
        val url = cognition.startMesh(port = 0).getOrThrow().single()
        assertTrue(url.startsWith("http://127.0.0.1:"))
        assertTrue(cognition.startMesh(port = 0).isFailure)
        val connection = URL("$url/api/v1/mesh/status").openConnection() as HttpURLConnection
        val body = connection.inputStream.bufferedReader().readText()
        assertEquals(200, connection.responseCode)
        assertTrue(body, body.contains("\"totalAtoms\""))
        cognition.stopMesh()
        assertTrue(cognition.status.value.meshUrls.isEmpty())
        assertTrue(runCatching { (URL("$url/api/v1/health").openConnection() as HttpURLConnection).responseCode }.isFailure)
    }
}
