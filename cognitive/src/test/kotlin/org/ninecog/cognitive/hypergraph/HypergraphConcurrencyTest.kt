package org.ninecog.cognitive.hypergraph

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The app's coroutines and the mesh API server's request threads use one hypergraph at the same
 * time; concurrent writers and readers must neither throw nor lose updates.
 */
class HypergraphConcurrencyTest {

    @Test
    fun `concurrent writers and readers neither throw nor lose atoms`() {
        val graph = Hypergraph()
        val writers = 4
        val perWriter = 500
        val pool = Executors.newFixedThreadPool(writers + 2)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(writers)

        repeat(writers) { w ->
            pool.execute {
                try {
                    start.await()
                    repeat(perWriter) { i ->
                        val id = "w$w-$i"
                        graph.addAtom(Atom(id, AtomType.CONCEPT, id, attentionValue = AttentionValue(sti = 0.5f, lti = 0.5f)))
                        if (i > 0) graph.addLink(HyperLink("l-$id", LinkType.SIMILARITY, listOf("w$w-${i - 1}", id)))
                        if (i % 7 == 0) graph.removeAtom("w$w-${i / 2}-gone")
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }
        // Readers iterate the whole graph while it changes
        repeat(2) {
            pool.execute {
                try {
                    start.await()
                    while (done.count > 0) {
                        graph.getStats()
                        graph.getAllAtoms().size
                        graph.getActiveAtoms(0.1f)
                        graph.findDanglingLinks()
                        graph.getMeshConnectivity(0.1f)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        start.countDown()
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)

        assertNull("concurrent access failed: ${failure.get()}", failure.get())
        assertEquals(writers * perWriter, graph.getStats().atomCount)
        assertEquals(writers * (perWriter - 1), graph.getStats().linkCount)
    }
}
