package org.ninecog.cognitive.timecrystal

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/** Dynamics of the time crystal neuron: periodicity, synchronisation, nesting and integration. */
class TimeCrystalNeuronTest {

    private val model = TimeCrystalNeuronModel.build()

    private fun neuron(coupling: Double = 1.0, pacDepth: Double = 0.5, spread: Double = 0.5) =
        TimeCrystalNeuron(model, TimeCrystalConfig(coupling = coupling, pacDepth = pacDepth, initialPhaseSpread = spread))

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % (2 * PI)
        return minOf(d, 2 * PI - d)
    }

    @Test
    fun `uncoupled oscillators advance exactly t over period turns`() {
        val n = neuron(coupling = 0.0)
        listOf(0.5, 1.234, 3.0, 7.611).forEach { n.advance(it) }
        val t = 12.345
        assertEquals(t, n.timeSeconds, 1e-12)
        model.components.forEach { c ->
            val turns = (n.unwrappedPhaseOf(c.key) - n.initialPhaseOf(c.key)) / (2 * PI)
            assertEquals(c.key.label, t / c.periodSeconds, turns, 1e-9)
        }
    }

    @Test
    fun `with coupling 0 the sys-n state repeats after one cycle of 1716 s`() {
        val n = neuron(coupling = 0.0, pacDepth = 0.6)
        n.advance(1.2345)
        val before = n.sysNState()
        val scalesBefore = n.scaleStates()
        val phasesBefore = model.components.associate { it.key to n.phaseOf(it.key) }
        val rhythmBefore = n.universalRhythm()

        n.advance(model.cycleLengthSeconds)

        val after = n.sysNState()
        assertEquals(before.activeUniversal, after.activeUniversal)
        assertEquals(before.activeParticular, after.activeParticular)
        assertEquals(before.cyclePosition, after.cyclePosition, 1e-9)
        assertTrue(before.activeUniversal.isNotEmpty() || before.activeParticular.isNotEmpty())
        model.components.forEach { assertEquals(it.key.label, 0.0, angleDiff(phasesBefore.getValue(it.key), n.phaseOf(it.key)), 1e-6) }
        n.scaleStates().zip(scalesBefore).forEach { (a, b) ->
            assertEquals(0.0, angleDiff(a.phase, b.phase), 1e-6)
            assertEquals(b.amplitude, a.amplitude, 1e-6)
            assertEquals(b.orderParameter, a.orderParameter, 1e-9)
        }
        assertEquals(rhythmBefore, n.universalRhythm(), 1e-6)
    }

    @Test
    fun `half a cycle is not a period - the 0_16 s scale is half a turn off`() {
        val n = neuron(coupling = 0.0)
        val key = ComponentKey("Ch-Co", TemporalScale.MEDIUM_SLOW)
        val start = n.phaseOf(key)
        n.advance(model.cycleLengthSeconds / 2)
        assertEquals(PI, angleDiff(start, n.phaseOf(key)), 1e-6)
        // ...while the 8 ms scale is back where it started (858 s is a whole number of its periods)
        assertEquals(0.0, angleDiff(n.initialPhaseOf(ComponentKey("Ax", TemporalScale.ULTRA_FAST)),
            n.phaseOf(ComponentKey("Ax", TemporalScale.ULTRA_FAST))), 1e-6)
    }

    @Test
    fun `coupling synchronises the oscillators of a scale`() {
        val free = neuron(coupling = 0.0)
        val coupled = neuron(coupling = 2.0)
        val initialR = free.scaleStates().associate { it.scale to it.orderParameter }
        free.advance(20.0)
        coupled.advance(20.0)
        val freeR = free.scaleStates()
        val coupledR = coupled.scaleStates()
        var desynchronised = 0
        freeR.zip(coupledR).forEach { (f, c) ->
            // Uncoupled oscillators of a scale share a frequency: their spread, and so r, never changes
            assertEquals(initialR.getValue(f.scale), f.orderParameter, 1e-9)
            if (c.oscillators > 1) {
                assertTrue("${c.scale}: r=${c.orderParameter}", c.orderParameter > 0.999)
                if (f.orderParameter < 0.9) desynchronised++
                assertTrue(c.orderParameter >= f.orderParameter)
            } else {
                assertEquals(1.0, c.orderParameter, 1e-12)
            }
        }
        assertTrue("the initial phases are spread out", desynchronised >= 3)
    }

    @Test
    fun `the slow phase sets the fast amplitude (phase-amplitude coupling)`() {
        // Phases start together, so each scale's mean field has r = 1
        val n = neuron(coupling = 0.0, pacDepth = 0.8, spread = 0.0)
        val fast = TemporalScale.ULTRA_SLOW.key
        val slow = TemporalScale.SLOWEST.key
        val amplitudes = mutableListOf<Double>()
        val slowCos = mutableListOf<Double>()
        repeat(500) {
            n.advance(0.007)
            val states = n.scaleStates().associateBy { it.scale }
            val parent = states.getValue(slow)
            val a = states.getValue(fast).amplitude
            assertEquals(1 - 0.8 * (1 - parent.orderParameter * cos(parent.phase)) / 2, a, 1e-12)
            amplitudes += a
            slowCos += cos(parent.phase)
            assertEquals(1.0, parent.amplitude, 0.0)  // the slowest scale is not modulated
        }
        assertTrue(pearson(amplitudes, slowCos) > 0.999)
        assertEquals(0.8, amplitudes.max() - amplitudes.min(), 0.01)  // 1 at the slow peak, 1 - 0.8 at the trough

        val flat = neuron(pacDepth = 0.0)
        flat.advance(1.3)
        flat.scaleStates().forEach { assertEquals(1.0, it.amplitude, 0.0) }
    }

    @Test
    fun `results do not depend on how time is split into calls`() {
        val once = neuron(coupling = 2.0)
        val fine = neuron(coupling = 2.0)
        val uneven = neuron(coupling = 2.0)
        once.advance(10.0)
        repeat(1000) { fine.advance(0.01) }
        var left = 10.0
        var step = 0.0013
        while (left > 0) {
            val dt = minOf(step, left)
            uneven.advance(dt)
            left -= dt
            step = if (step > 0.5) 0.0013 else step * 1.7
        }
        model.components.forEach { c ->
            assertEquals(c.key.label, once.unwrappedPhaseOf(c.key), fine.unwrappedPhaseOf(c.key), 1e-6)
            assertEquals(c.key.label, once.unwrappedPhaseOf(c.key), uneven.unwrappedPhaseOf(c.key), 1e-6)
        }
        assertEquals(once.universalRhythm(), uneven.universalRhythm(), 1e-6)
    }

    @Test
    fun `universal rhythm averages the slow oscillators`() {
        val n = neuron(coupling = 0.0, spread = 0.0)
        assertEquals(1.0, n.universalRhythm(), 1e-12)  // every oscillator starts at its peak
        n.advance(0.25)   // 0.5 s scale at its trough, 1 s scale a quarter turn on
        assertEquals((3 * 0.0 + 3 * 0.5) / 6, n.universalRhythm(), 1e-9)
        n.advance(0.25)   // 0.5 s scale back at its peak, 1 s scale at its trough
        assertEquals((3 * 1.0 + 3 * 0.0) / 6, n.universalRhythm(), 1e-9)
        assertEquals(listOf("Bu@ultra_slow", "Au@ultra_slow", "Gl-S@ultra_slow"), n.sysNState().activeUniversal.map { it.label })
    }

    @Test
    fun `snapshot summarises the model and state and serialises`() {
        val n = neuron()
        n.advance(2.0)
        val s = n.snapshot()
        assertEquals("deep tree echo agent", s.context)
        assertEquals(listOf(3, 4, 3, 3), s.structure)
        assertEquals(1_716_000L, s.cycleLengthMs)
        assertEquals(26, s.componentCount)
        assertEquals(9, s.scales.size)
        assertEquals(6, s.universal.size)
        assertEquals(20, s.particular.size)
        assertEquals(s.universal.filter { it.active }.map { "${it.abbreviation}@${it.scale}" }, s.activeUniversal)
        assertTrue(s.universalRhythm in 0.0..1.0)
        assertEquals(s, Json.decodeFromString(TimeCrystalSnapshot.serializer(), Json.encodeToString(TimeCrystalSnapshot.serializer(), s)))
        n.reset()
        assertEquals(0.0, n.timeSeconds, 0.0)
        assertNotEquals(s.timeSeconds, n.snapshot().timeSeconds)
    }

    @Test
    fun `invalid input is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { neuron().advance(-1.0) }
        assertThrows(IllegalArgumentException::class.java) { neuron().advance(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalConfig(coupling = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { TimeCrystalConfig(pacDepth = 1.5) }
        assertThrows(IllegalArgumentException::class.java) { neuron().phaseOf(ComponentKey("Py", TemporalScale.SLOW)) }
    }

    private fun pearson(x: List<Double>, y: List<Double>): Double {
        val mx = x.average()
        val my = y.average()
        val cov = x.zip(y).sumOf { (a, b) -> (a - mx) * (b - my) }
        return cov / sqrt(x.sumOf { (it - mx) * (it - mx) } * y.sumOf { (it - my) * (it - my) })
    }
}
