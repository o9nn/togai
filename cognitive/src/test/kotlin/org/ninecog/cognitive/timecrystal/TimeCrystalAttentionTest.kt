package org.ninecog.cognitive.timecrystal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.hypergraph.AtomType

/** The cognitive engine's attention cycle is paced by its time crystal neuron. */
class TimeCrystalAttentionTest {

    private val targets = (1..4).map { "target-$it" }

    /** Times (after the slow scales have synchronised) of the universal rhythm's peak and trough. */
    private val peakAndTrough: Pair<Double, Double> by lazy {
        val probe = TimeCrystalNeuron.default()
        probe.advance(20.0)
        var best = 20.0 to probe.universalRhythm()
        var worst = best
        repeat(1000) { i ->
            probe.advance(0.001)
            val t = 20.0 + (i + 1) * 0.001
            val r = probe.universalRhythm()
            if (r > best.second) best = t to r
            if (r < worst.second) worst = t to r
        }
        assertTrue("rhythm swings: peak ${best.second}, trough ${worst.second}", best.second - worst.second > 0.5)
        best.first to worst.first
    }

    private fun neuronAt(t: Double) = TimeCrystalNeuron.default().also { it.advance(t) }

    private fun engine(neuron: TimeCrystalNeuron, modulation: Boolean): CognitiveEngine {
        val engine = CognitiveEngine(timeCrystal = neuron, timeCrystalModulation = modulation)
        // Busy, unlinked atoms fill the attentional focus (20 atoms) with the source, so the
        // targets get no funds and only receive attention by spreading from the source
        repeat(25) { engine.addAtom("filler-$it", AtomType.CONCEPT, "filler $it", 0.9f, 0.9f, 1.9f, 0.1f) }
        engine.addAtom("source", AtomType.CONCEPT, "source", 0.9f, 0.9f, 1.95f, 0.2f)
        targets.forEach { id ->
            engine.addAtom(id, AtomType.CONCEPT, id, 0.9f, 0.9f, 0.05f, 0.0f)
            engine.addLink("source", id, "relates")
        }
        return engine
    }

    private fun targetAttention(engine: CognitiveEngine): Double =
        engine.findAtoms { it.id in targets }.sumOf { it.attentionValue.sti.toDouble() }

    @Test
    fun `attention spreads further at the rhythm's peak than at its trough`() {
        val (peak, trough) = peakAndTrough
        val atPeak = engine(neuronAt(peak), modulation = true)
        val atTrough = engine(neuronAt(trough), modulation = true)
        assertTrue(atPeak.currentAttentionGain() > 1.25)
        assertTrue(atTrough.currentAttentionGain() < 0.75)

        val peakCycle = atPeak.runAttentionCycle(0.0)
        val troughCycle = atTrough.runAttentionCycle(0.0)
        assertEquals(targets.size, peakCycle.spreadingOperations)
        assertEquals(targets.size, troughCycle.spreadingOperations)

        val spreadAtPeak = targetAttention(atPeak)
        val spreadAtTrough = targetAttention(atTrough)
        assertTrue("peak $spreadAtPeak vs trough $spreadAtTrough", spreadAtPeak > spreadAtTrough * 1.2)
    }

    @Test
    fun `without modulation the rhythm has no effect`() {
        val (peak, trough) = peakAndTrough
        val a = engine(neuronAt(peak), modulation = false)
        val b = engine(neuronAt(trough), modulation = false)
        assertEquals(1.0, a.currentAttentionGain(), 0.0)
        a.runAttentionCycle(0.0)
        b.runAttentionCycle(0.0)
        assertEquals(targetAttention(a), targetAttention(b), 0.0)
        // Turning it on is a switch on the running engine
        a.timeCrystalModulation = true
        assertEquals(CognitiveEngine.attentionGain(a.timeCrystal.universalRhythm()), a.currentAttentionGain(), 0.0)
    }

    @Test
    fun `each cycle advances the neuron by the elapsed time, capped for long pauses`() {
        var now = 0L
        val engine = CognitiveEngine(timeCrystalModulation = true, nanoClock = { now })
        now += 2_500_000_000L
        engine.runAttentionCycle()
        assertEquals(2.5, engine.timeCrystal.timeSeconds, 1e-9)
        engine.runAttentionCycle(0.75)
        assertEquals(3.25, engine.timeCrystal.timeSeconds, 1e-9)
        now += 3_600_000_000_000L  // an hour
        assertEquals(CognitiveEngine.MAX_CRYSTAL_ADVANCE_SECONDS, engine.advanceTimeCrystal(), 0.0)

        val snapshot = engine.timeCrystalSnapshot(advanceToNow = false)
        assertTrue(snapshot.attentionModulation)
        assertEquals(CognitiveEngine.attentionGain(snapshot.universalRhythm), snapshot.attentionGain, 1e-12)
        assertEquals(3.25 + CognitiveEngine.MAX_CRYSTAL_ADVANCE_SECONDS, snapshot.timeSeconds, 1e-9)
        assertFalse(CognitiveEngine().timeCrystalModulation)
    }
}
