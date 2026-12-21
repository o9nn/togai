package org.ninelym.cognitive.distributed

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.ninelym.cognitive.hypergraph.Atom
import org.ninelym.cognitive.hypergraph.AtomType
import org.ninelym.cognitive.hypergraph.Hypergraph

class DistributedSyncTest {

    private data class Entry(
        override val id: String,
        override val timestamp: Long,
        override val nodeId: String,
        override val isRemoval: Boolean = false
    ) : CRDTEntry

    private lateinit var peerSocket: java.net.ServerSocket

    @Before
    fun setUp() {
        peerSocket = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    }

    @After
    fun tearDown() {
        peerSocket.close()
    }

    private fun connectedNode(id: String, peerId: String): DistributedCognitiveSynchronization {
        val node = DistributedCognitiveSynchronization(id, Hypergraph())
        val result = runBlocking { node.connectPeer(peerId, "http://127.0.0.1:${peerSocket.localPort}") }
        assertTrue(result.message, result.success)
        return node
    }

    // ---- SyncStatistics ----

    @Test
    fun `receive counts messages bytes and merged operations`() {
        val a = DistributedCognitiveSynchronization("A", Hypergraph())
        a.localAddAtom(Atom("x", AtomType.CONCEPT, "x"))
        a.localUpdateAttention("x", 0.5f)
        val b = connectedNode("B", "A")

        val data = a.getFullSyncData()
        val result = b.receiveSyncData("A", data)
        assertTrue(result.success)
        assertEquals(2, result.mergedCount)

        val stats = b.getSyncStatus().statistics
        assertEquals(1, stats.messagesReceived)
        assertTrue(stats.bytesReceived > 0)
        assertEquals(2, stats.remoteOperations)

        // Re-delivery is another received message but changes nothing
        b.receiveSyncData("A", data, receivedBytes = 100)
        val again = b.getSyncStatus().statistics
        assertEquals(2, again.messagesReceived)
        assertEquals(stats.bytesReceived + 100, again.bytesReceived)
        assertEquals(2, again.remoteOperations)
        assertEquals(0, again.conflicts)
    }

    @Test
    fun `concurrent writes to the same atom are counted as conflicts`() {
        val a = DistributedCognitiveSynchronization("A", Hypergraph())
        val b = connectedNode("B", "A")
        b.localAddAtom(Atom("x", AtomType.CONCEPT, "from-b"))
        Thread.sleep(2)
        a.localAddAtom(Atom("x", AtomType.CONCEPT, "from-a"))

        b.receiveSyncData("A", a.getFullSyncData())
        b.receiveSyncData("A", a.getFullSyncData()) // same write again: not a new conflict

        val stats = b.getSyncStatus().statistics
        assertEquals(1, stats.conflicts)
        assertEquals(1, stats.conflictsResolved)
    }

    // ---- LWWElementSet ----

    @Test
    fun `LWW delta includes removals and works for any entry type`() {
        val set = LWWElementSet<Entry>()
        set.add(Entry("a", 1, "n"), 1)
        val mark = set.currentVersion()
        set.add(Entry("b", 2, "n"), 2)
        set.remove(Entry("a", 3, "n", isRemoval = true), 3)

        val delta = set.getDeltaSince(mark)
        assertEquals(listOf("b", "a"), delta.map { it.id })
        assertTrue(delta.last().isRemoval)

        val replica = LWWElementSet<Entry>()
        set.getDeltaSince(0).forEach { replica.merge(it) }
        assertNull(replica.lookup("a"))
        assertNotNull(replica.lookup("b"))
        assertTrue(set.getDeltaSince(set.currentVersion()).isEmpty())
    }

    @Test
    fun `LWW equal-timestamp adds from different nodes are unresolved conflicts`() {
        val set = LWWElementSet<Entry>()
        set.add(Entry("a", 5, "n1"), 5)
        val outcome = set.mergeEntry(Entry("a", 5, "n2"))
        assertTrue(outcome.conflict)
        assertFalse(outcome.conflictResolved)
        assertFalse(outcome.changed)
    }

    @Test
    fun `atom removal reaches a peer through the delta`() {
        val a = DistributedCognitiveSynchronization("A", Hypergraph())
        val bGraph = Hypergraph()
        val b = DistributedCognitiveSynchronization("B", bGraph)
        runBlocking { b.connectPeer("A", "http://127.0.0.1:${peerSocket.localPort}") }

        a.localAddAtom(Atom("x", AtomType.CONCEPT, "x"))
        b.receiveSyncData("A", a.getFullSyncData())
        assertNotNull(bGraph.getAtom("x"))

        Thread.sleep(2)
        a.localRemoveAtom("x")
        b.receiveSyncData("A", a.getFullSyncData())
        assertNull(bGraph.getAtom("x"))
    }

    // ---- GCounterMap ----

    @Test
    fun `GCounter delta uses versions and includes merged counters`() {
        val counter = GCounterMap<String>()
        counter.increment("k", "n1", 1f)
        val mark = counter.currentVersion()
        assertTrue(counter.getDeltaSince(mark).isEmpty())

        assertTrue(counter.merge("k", "n2", 4f))
        assertFalse(counter.merge("k", "n2", 3f))
        val delta = counter.getDeltaSince(mark)
        assertEquals(listOf(CounterUpdate("k", "n2", 4f)), delta)
        assertEquals(2, counter.getDeltaSince(0).size)
    }

    @Test
    fun `GCounter updates keep non-String keys`() {
        val counter = GCounterMap<Int>()
        counter.increment(7, "n1", 2f)
        val updates = counter.getAllUpdates()
        assertEquals(listOf(CounterUpdate(7, "n1", 2f)), updates)
        assertEquals(1, counter.getDeltaSince(0).size)
    }
}
