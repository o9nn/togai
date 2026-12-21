package org.ninecog.cognitive.federated

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pairwise-mask secure aggregation and per-participant local training.
 */
class SecureAggregationTest {

    @Test
    fun `masked sum equals the plain sum while each masked vector hides its input`() {
        val rng = java.util.Random(5)
        val clients = (0 until 4).map { SecureAggregationClient("p$it") }
        val keys = clients.associate { it.participantId to it.publicKey }
        val inputs = clients.map { DoubleArray(6) { rng.nextGaussian() * 3 } }

        val masked = clients.zip(inputs).map { (client, x) -> client.maskInput(x, roundId = 7, peerPublicKeys = keys) }

        // What the server sees is not the participant's quantised input
        masked.zip(inputs).forEach { (m, x) ->
            val raw = SecureAggregation.quantize(x)
            assertFalse(m.contentEquals(raw))
            assertTrue(m.indices.all { i -> m[i] != raw[i] })
        }

        val aggregate = SecureAggregation.aggregate(masked)
        val plainSum = DoubleArray(6) { i -> inputs.sumOf { it[i] } }
        for (i in plainSum.indices) assertEquals(plainSum[i], aggregate[i], 1e-5)
    }

    @Test
    fun `masks differ between rounds and do not cancel without every participant`() {
        val clients = (0 until 3).map { SecureAggregationClient("p$it") }
        val keys = clients.associate { it.participantId to it.publicKey }
        val x = DoubleArray(3) { 1.0 }
        val round1 = clients[0].maskInput(x, 1, keys)
        val round2 = clients[0].maskInput(x, 2, keys)
        assertFalse(round1.contentEquals(round2))

        val partial = SecureAggregation.aggregate(clients.take(2).map { it.maskInput(x, 1, keys) })
        assertTrue(kotlin.math.abs(partial[0] - 2.0) > 1.0, "a missing participant leaves masks uncancelled")
    }

    @Test
    fun `payload encoding round-trips`() {
        val v = longArrayOf(Long.MIN_VALUE, -1, 0, 42, Long.MAX_VALUE)
        assertTrue(v.contentEquals(SecureAggregation.decode(SecureAggregation.encode(v))))
    }

    private val capabilities = FederatedLearningEngine.ParticipantCapabilities(
        computePower = 0.8f, bandwidthMbps = 50f, batteryLevel = 0.9f, isPluggedIn = true, availableMemoryMb = 2048
    )

    /** Squared error of a linear model y = w·x on one (x, y) example. */
    private val squaredError: (FloatArray, Pair<FloatArray, Float>) -> Pair<Float, FloatArray> = { w, (x, y) ->
        val err = w.indices.sumOf { (w[it] * x[it]).toDouble() }.toFloat() - y
        0.5f * err * err to FloatArray(w.size) { err * x[it] }
    }

    private fun localData(seed: Long, n: Int, trueW: FloatArray): List<Pair<FloatArray, Float>> {
        val rng = java.util.Random(seed)
        return List(n) {
            val x = FloatArray(trueW.size) { rng.nextGaussian().toFloat() }
            x to trueW.indices.sumOf { (trueW[it] * x[it]).toDouble() }.toFloat()
        }
    }

    @Test
    fun `each participant trains on its own data and secure aggregation gives the weighted mean`(): Unit = runBlocking {
        val config = FederatedLearningEngine.FederatedConfig(
            learningRate = 0.1f, noiseMultiplier = 0f, clipNorm = 1e6f, secureAggregationEnabled = true
        )
        val engine = FederatedLearningEngine(config)
        val trueW = floatArrayOf(1f, -2f, 0.5f)
        val datasets = listOf(localData(1, 20, trueW), localData(2, 50, trueW), localData(3, 30, trueW))
        val trainers = datasets.map { DatasetTrainer(it, squaredError) }
        trainers.forEachIndexed { i, t -> engine.registerParticipant("device$i", capabilities, t) }
        engine.initializeGlobalModel(3)

        val before = engine.getGlobalModelWeights()
        val local = trainers.map { it.train(before, 0) }
        val total = local.sumOf { it.sampleCount }.toFloat()
        val expected = FloatArray(3) { i -> before[i] - 0.1f * local.sumOf { (it.update[i] * it.sampleCount).toDouble() }.toFloat() / total }
        val expectedLoss = local.sumOf { (it.loss * it.sampleCount).toDouble() }.toFloat() / total

        val result = engine.runFederatedRound()
        val after = engine.getGlobalModelWeights()
        for (i in 0 until 3) assertEquals(expected[i], after[i], 1e-4f)
        assertEquals(expectedLoss, result.aggregatedLoss, 1e-4f)
        assertEquals(3, result.participantsCount)
    }

    @Test
    fun `federated training on per-participant data reduces the loss`(): Unit = runBlocking {
        val engine = FederatedLearningEngine(
            FederatedLearningEngine.FederatedConfig(learningRate = 0.2f, noiseMultiplier = 0f, clipNorm = 1e6f)
        )
        val trueW = floatArrayOf(1f, -2f, 0.5f)
        listOf(11L, 12L, 13L).forEachIndexed { i, seed ->
            engine.registerParticipant("device$i", capabilities, DatasetTrainer(localData(seed, 40, trueW), squaredError, localSteps = 3, localLearningRate = 0.2f))
        }
        engine.initializeGlobalModel(3)
        val result = engine.runFederatedTraining(rounds = 15)
        assertTrue(result.convergenceHistory.last() < result.convergenceHistory.first() / 10)
        val w = engine.getGlobalModelWeights()
        for (i in 0 until 3) assertEquals(trueW[i], w[i], 0.05f)
    }

    @Test
    fun `a participant dropping out fails a securely aggregated round`(): Unit = runBlocking {
        val engine = FederatedLearningEngine(FederatedLearningEngine.FederatedConfig(noiseMultiplier = 0f))
        val trueW = floatArrayOf(1f)
        engine.registerParticipant("ok0", capabilities, DatasetTrainer(localData(1, 5, trueW), squaredError))
        engine.registerParticipant("ok1", capabilities, DatasetTrainer(localData(2, 5, trueW), squaredError))
        engine.registerParticipant("offline", capabilities, LocalTrainer.of(5) { _, _ -> throw RuntimeException("offline") })
        engine.initializeGlobalModel(1)
        val error = assertFailsWith<IllegalStateException> { engine.runFederatedRound() }
        assertTrue(error.message!!.contains("no dropout recovery"))
    }
}
