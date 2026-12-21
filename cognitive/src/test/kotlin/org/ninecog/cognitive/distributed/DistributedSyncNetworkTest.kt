package org.ninecog.cognitive.distributed

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.api.CognitiveMeshAPI
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.Hypergraph
import org.ninecog.cognitive.hypergraph.TruthValue

/**
 * Two engine instances, each with its own hypergraph, sync node and mesh server on an ephemeral
 * port, synchronise over real HTTP.
 */
class DistributedSyncNetworkTest {

    private class Node(id: String) {
        val graph = Hypergraph()
        val engine = CognitiveEngine(graph)
        val sync = DistributedCognitiveSynchronization(id, graph, SyncConfig(syncIntervalMs = 60_000))
        val api = CognitiveMeshAPI(engine, port = 0)
        val url: String = "http://127.0.0.1:${runBlocking { api.start(sync = sync) }}"
    }

    private val nodes = mutableListOf<Node>()

    private fun node(id: String) = Node(id).also { nodes += it }

    @After
    fun tearDown() {
        nodes.forEach { it.sync.stopSync(); it.api.stop() }
    }

    @Test
    fun `two engines exchange vector clocks and atoms in both directions`() {
        val a = node("A")
        val b = node("B")
        a.sync.localAddAtom(Atom("from-a", AtomType.CONCEPT, "alpha", TruthValue(0.9f, 0.8f)))
        b.sync.localAddAtom(Atom("from-b", AtomType.CONCEPT, "beta"))

        val result = runBlocking { b.sync.connectPeer("A", a.url, localEndpoint = b.url) }
        assertTrue(result.message, result.success)

        // The handshake exchanged real clocks: B saw A's write, A registered B with B's clock
        assertEquals(1L, b.sync.getConvergenceStatus("A")!!.peerClock.getTime("A"))
        assertTrue(a.sync.getSyncStatus().connectedPeers == 1)

        // Initial sync: B pulled A's state and pushed its own
        assertEquals("alpha", b.graph.getAtom("from-a")!!.name)
        assertEquals(0.9f, b.graph.getAtom("from-a")!!.truthValue.strength)
        assertEquals("beta", a.graph.getAtom("from-b")!!.name)
        assertNotNull(a.engine.findAtoms { it.id == "from-b" }.firstOrNull())

        // Later writes on A reach B through A's push to the endpoint B advertised
        a.sync.localAddAtom(Atom("later", AtomType.PREDICATE, "later"))
        a.sync.localUpdateAttention("from-a", 0.4f)
        assertEquals(1, runBlocking { a.sync.syncWithPeers() })
        assertNotNull(b.graph.getAtom("later"))
        assertTrue(b.sync.getSyncStatus().attentionEntryCount >= 1)

        // Removals travel as tombstones
        Thread.sleep(2)
        a.sync.localRemoveAtom("later")
        assertEquals(1, runBlocking { a.sync.syncWithPeers() })
        assertNull(b.graph.getAtom("later"))

        val bStats = b.sync.getSyncStatus().statistics
        assertTrue(bStats.messagesReceived >= 3)
        assertTrue(bStats.bytesReceived > 0)
        val aStats = a.sync.getSyncStatus().statistics
        assertTrue(aStats.messagesSent >= 2)
        assertTrue(aStats.bytesSent > 0)
    }

    @Test
    fun `local changes are pushed by the running sync loop`() {
        val a = node("A")
        val b = node("B")
        a.sync.startSync()
        b.sync.startSync()
        assertTrue(runBlocking { b.sync.connectPeer("A", a.url, localEndpoint = b.url) }.success)

        a.sync.localAddAtom(Atom("pushed", AtomType.CONCEPT, "pushed"))
        val deadline = System.currentTimeMillis() + 5000
        while (b.graph.getAtom("pushed") == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertNotNull(b.graph.getAtom("pushed"))
    }

    @Test
    fun `handshake fails for a wrong peer id or an endpoint that is not a sync server`() {
        val a = node("A")
        val b = node("B")
        val wrongId = runBlocking { b.sync.connectPeer("C", a.url) }
        assertFalse(wrongId.success)
        assertTrue(wrongId.message, "is A, not C" in wrongId.message)

        val plain = CognitiveMeshAPI(CognitiveEngine(), port = 0)
        val port = runBlocking { plain.start() }
        try {
            val noSync = runBlocking { b.sync.connectPeer("A", "http://127.0.0.1:$port") }
            assertFalse(noSync.success)
        } finally {
            plain.stop()
        }
        val unreachable = runBlocking { b.sync.connectPeer("A", "http://127.0.0.1:1") }
        assertFalse(unreachable.success)
        assertEquals(0, b.sync.getSyncStatus().connectedPeers)
    }
}
