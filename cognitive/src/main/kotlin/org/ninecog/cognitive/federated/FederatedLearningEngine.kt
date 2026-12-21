package org.ninecog.cognitive.federated

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Federated Learning Engine - Phase 4B: Distributed Cognitive Mesh
 *
 * Coordinates privacy-preserving training of one global weight vector across participants that
 * keep their data to themselves:
 * - **Participants and local training.** Each participant registered with a [LocalTrainer] (e.g.
 *   a [DatasetTrainer] over its own dataset) computes its own update from the current global
 *   weights; nothing but that update leaves the participant. The engine runs every participant's
 *   trainer in this process. Moving weights and updates between devices is the caller's job:
 *   a [LocalTrainer] implementation can be a proxy that sends the weights to a remote device and
 *   returns its reply.
 * - **Aggregation.** The server step is w ← w − learningRate · Σ n_i u_i / Σ n_i over the
 *   participants' updates u_i weighted by their sample counts n_i (FedAvg weighting; with
 *   [DatasetTrainer]'s pseudo-gradient over several local steps this is FedAvg proper).
 * - **Differential privacy.** Each update is clipped to [FederatedConfig.clipNorm] and Gaussian
 *   noise with standard deviation clipNorm · noiseMultiplier is added on the participant side
 *   (local Gaussian mechanism). The privacy-budget figures are a simplified advanced-composition
 *   estimate, not a tight accountant.
 * - **Secure aggregation** ([FederatedConfig.secureAggregationEnabled]): updates are masked with
 *   pairwise ECDH (P-256)-derived masks ([SecureAggregation]) so the aggregator only sees masked vectors
 *   whose sum equals the plain weighted sum. There is no dropout recovery: if a selected
 *   participant fails, the round fails.
 * - **Client selection** by capability, contribution and data size.
 */
class FederatedLearningEngine(
    private val config: FederatedConfig = FederatedConfig()
) {

    private val participants = ConcurrentHashMap<String, FederatedParticipant>()
    private val trainers = ConcurrentHashMap<String, LocalTrainer>()
    private val aggregationClients = ConcurrentHashMap<String, SecureAggregationClient>()
    private val roundHistory = mutableListOf<FederatedRound>()
    private val globalModel = GlobalModelState()
    private val mutex = Mutex()
    private val secureRandom = SecureRandom()

    /**
     * Configuration for federated learning
     */
    data class FederatedConfig(
        val minParticipants: Int = 3,
        val maxParticipants: Int = 100,
        val roundsPerEpoch: Int = 10,
        val localEpochs: Int = 5,
        val learningRate: Float = 0.01f,
        val batchSize: Int = 32,
        val participantSelectionFraction: Float = 0.3f,
        val differentialPrivacyEpsilon: Float = 1.0f,
        val differentialPrivacyDelta: Float = 1e-5f,
        val noiseMultiplier: Float = 1.1f,
        val clipNorm: Float = 1.0f,
        val secureAggregationEnabled: Boolean = true,
        /** Maximum time to wait for participant updates in a round; 0 or less means no limit. */
        val roundTimeoutMs: Long = 0L
    )

    /**
     * Represents a participant in federated learning
     */
    data class FederatedParticipant(
        val id: String,
        val name: String,
        val datasetSize: Int,
        var lastSeen: Long,
        var contributionScore: Float = 0f,
        var roundsParticipated: Int = 0,
        var localModelVersion: Int = 0,
        val capabilities: ParticipantCapabilities,
        var isActive: Boolean = true
    )

    /**
     * Participant capabilities for selection
     */
    data class ParticipantCapabilities(
        val computePower: Float,      // 0-1 scale
        val bandwidthMbps: Float,
        val batteryLevel: Float,      // 0-1 scale
        val isPluggedIn: Boolean,
        val availableMemoryMb: Int
    )

    /**
     * Model update from participant
     */
    data class ModelUpdate(
        val participantId: String,
        val roundId: Int,
        val gradients: FloatArray,
        val datasetSize: Int,
        val localLoss: Float,
        val timestamp: Long,
        /** With secure aggregation: the masked vector ([SecureAggregation.encode]); [gradients] is then empty and [localLoss] NaN. */
        val encryptedPayload: ByteArray? = null
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ModelUpdate) return false
            return participantId == other.participantId && roundId == other.roundId
        }

        override fun hashCode(): Int = participantId.hashCode() + roundId
    }

    /**
     * Federated learning round
     */
    data class FederatedRound(
        val roundId: Int,
        val startTime: Long,
        var endTime: Long? = null,
        val selectedParticipants: List<String>,
        val updates: MutableList<ModelUpdate> = mutableListOf(),
        var aggregatedGradients: FloatArray? = null,
        var globalLoss: Float = 0f,
        var status: RoundStatus = RoundStatus.IN_PROGRESS
    )

    /**
     * Lifecycle state of a training round. A round starts IN_PROGRESS, moves to AGGREGATING once
     * participant updates are in, and ends COMPLETED when the global model was updated, or FAILED
     * when it could not complete (no participant updates, collection timed out, or aggregation
     * error such as mismatched gradient dimensions).
     */
    enum class RoundStatus {
        IN_PROGRESS,
        AGGREGATING,
        COMPLETED,
        FAILED
    }

    /**
     * Global model state
     */
    inner class GlobalModelState {
        var weights: FloatArray = FloatArray(0)
        var version: Int = 0
        var lastUpdated: Long = System.currentTimeMillis()
        val updateHistory = mutableListOf<GlobalModelUpdate>()

        fun initialize(dimensions: Int) {
            weights = FloatArray(dimensions) { (secureRandom.nextGaussian() * 0.01).toFloat() }
            version = 0
            lastUpdated = System.currentTimeMillis()
        }

        fun update(newWeights: FloatArray, participants: Int, loss: Float) {
            weights = newWeights.copyOf()
            version++
            lastUpdated = System.currentTimeMillis()
            updateHistory.add(GlobalModelUpdate(version, lastUpdated, participants, loss))
        }
    }

    /**
     * Result of federated training round
     */
    data class FederatedRoundResult(
        val roundId: Int,
        val participantsCount: Int,
        val aggregatedLoss: Float,
        val globalModelVersion: Int,
        val convergenceMetric: Float,
        val executionTime: Long,
        val privacyBudgetUsed: Float
    )

    /**
     * Overall federated learning result
     */
    data class FederatedTrainingResult(
        val totalRounds: Int,
        val finalLoss: Float,
        val finalModelVersion: Int,
        val totalParticipants: Int,
        val convergenceHistory: List<Float>,
        val privacyBudgetRemaining: Float,
        val executionTime: Long
    )

    // ============================================
    // PARTICIPANT MANAGEMENT
    // ============================================

    /**
     * Register a new participant
     */
    suspend fun registerParticipant(
        name: String,
        datasetSize: Int,
        capabilities: ParticipantCapabilities
    ): String = mutex.withLock {
        val participantId = generateParticipantId(name)

        val participant = FederatedParticipant(
            id = participantId,
            name = name,
            datasetSize = datasetSize,
            lastSeen = System.currentTimeMillis(),
            capabilities = capabilities
        )

        participants[participantId] = participant
        aggregationClients[participantId] = SecureAggregationClient(participantId)
        participantId
    }

    /**
     * Register a participant that trains on its own data with [trainer]; its dataset size is
     * [LocalTrainer.sampleCount]. Rounds run with [runFederatedRound] without a training function
     * use each participant's own trainer.
     */
    suspend fun registerParticipant(
        name: String,
        capabilities: ParticipantCapabilities,
        trainer: LocalTrainer
    ): String {
        val id = registerParticipant(name, trainer.sampleCount, capabilities)
        trainers[id] = trainer
        return id
    }

    /**
     * Update participant status
     */
    suspend fun updateParticipantStatus(
        participantId: String,
        capabilities: ParticipantCapabilities
    ) = mutex.withLock {
        participants[participantId]?.let {
            participants[participantId] = it.copy(
                lastSeen = System.currentTimeMillis(),
                capabilities = capabilities
            )
        }
    }

    /**
     * Remove inactive participants
     */
    suspend fun pruneInactiveParticipants(maxInactiveMs: Long = 3600000) = mutex.withLock {
        val cutoff = System.currentTimeMillis() - maxInactiveMs
        participants.values.filter { it.lastSeen <= cutoff }.forEach {
            it.isActive = false
        }
    }

    /**
     * Select participants for a round
     */
    private fun selectParticipants(requireTrainer: Boolean): List<String> {
        val activeParticipants = participants.values.filter {
            it.isActive && isParticipantEligible(it) && (!requireTrainer || trainers.containsKey(it.id))
        }

        if (activeParticipants.size < config.minParticipants) {
            return emptyList()
        }

        // Score-based selection considering capabilities and contribution
        val scored = activeParticipants.map { p ->
            val capabilityScore = (p.capabilities.computePower +
                    p.capabilities.bandwidthMbps / 100f +
                    p.capabilities.batteryLevel +
                    (if (p.capabilities.isPluggedIn) 0.2f else 0f)) / 4f

            val contributionScore = p.contributionScore
            val dataScore = p.datasetSize.toFloat() / activeParticipants.maxOf { it.datasetSize }

            p.id to (capabilityScore * 0.4f + contributionScore * 0.3f + dataScore * 0.3f)
        }.sortedByDescending { it.second }

        val numToSelect = (activeParticipants.size * config.participantSelectionFraction)
            .toInt()
            .coerceIn(config.minParticipants, config.maxParticipants)

        return scored.take(numToSelect).map { it.first }
    }

    /**
     * Check if participant is eligible for selection
     */
    private fun isParticipantEligible(participant: FederatedParticipant): Boolean {
        return participant.capabilities.batteryLevel > 0.2f &&
                participant.capabilities.availableMemoryMb > 100 &&
                (System.currentTimeMillis() - participant.lastSeen) < 60000
    }

    // ============================================
    // FEDERATED AVERAGING (FedAvg)
    // ============================================

    /**
     * Initialize global model
     */
    suspend fun initializeGlobalModel(dimensions: Int) = mutex.withLock {
        globalModel.initialize(dimensions)
    }

    /**
     * Get current global model weights
     */
    fun getGlobalModelWeights(): FloatArray = globalModel.weights.copyOf()

    /**
     * Get global model version
     */
    fun getGlobalModelVersion(): Int = globalModel.version

    /**
     * Run one round in which every selected participant trains with its own [LocalTrainer]
     * (participants registered without one are not selected).
     */
    suspend fun runFederatedRound(): FederatedRoundResult =
        runRound(requireTrainer = true) { participant -> trainers.getValue(participant.id) }

    /**
     * Run one round with a single training function shared by all selected participants: it is
     * called once per participant with the global weights and that participant's dataset size and
     * returns (update, loss). The function itself does not know which participant it serves, so
     * this form suits simulations and callers that dispatch to devices themselves; for genuine
     * per-participant training register participants with a [LocalTrainer] and call
     * [runFederatedRound] without arguments.
     */
    suspend fun runFederatedRound(
        localTrainingFn: suspend (FloatArray, Int) -> Pair<FloatArray, Float>
    ): FederatedRoundResult = runRound(requireTrainer = false) { participant ->
        LocalTrainer.of(participant.datasetSize) { weights, _ -> localTrainingFn(weights, participant.datasetSize) }
    }

    private suspend fun runRound(
        requireTrainer: Boolean,
        trainerFor: (FederatedParticipant) -> LocalTrainer
    ): FederatedRoundResult {
        val startTime = System.currentTimeMillis()
        val roundId = roundHistory.size

        // Select participants
        val selectedParticipants = selectParticipants(requireTrainer)
        if (selectedParticipants.size < config.minParticipants) {
            throw IllegalStateException("Not enough participants: ${selectedParticipants.size} < ${config.minParticipants}")
        }

        val round = FederatedRound(
            roundId = roundId,
            startTime = startTime,
            selectedParticipants = selectedParticipants
        )
        roundHistory.add(round)

        // Collect updates from participants (simulated local training)
        val updates = if (config.roundTimeoutMs > 0) {
            withTimeoutOrNull(config.roundTimeoutMs) {
                collectLocalUpdates(roundId, selectedParticipants, trainerFor)
            } ?: failRound(round, "participant updates not received within ${config.roundTimeoutMs}ms")
        } else {
            collectLocalUpdates(roundId, selectedParticipants, trainerFor)
        }
        round.updates.addAll(updates)
        if (updates.isEmpty()) {
            failRound(round, "no participant updates")
        }
        if (config.secureAggregationEnabled && updates.size != selectedParticipants.size) {
            failRound(round, "secure aggregation needs every selected participant " +
                "(${updates.size} of ${selectedParticipants.size} responded; no dropout recovery)")
        }

        // Aggregate updates
        round.status = RoundStatus.AGGREGATING
        val aggregatedResult = try {
            aggregateUpdates(updates).also { result ->
                val modelSize = globalModel.weights.size
                if (result.gradients.size != modelSize) {
                    throw IllegalArgumentException(
                        "gradient dimension ${result.gradients.size} does not match model dimension $modelSize"
                    )
                }
            }
        } catch (e: Exception) {
            failRound(round, "aggregation error: ${e.message}")
        }

        // Apply aggregated gradients to global model
        mutex.withLock {
            val newWeights = applyGradients(globalModel.weights, aggregatedResult.gradients)
            globalModel.update(newWeights, updates.size, aggregatedResult.averageLoss)
        }

        round.aggregatedGradients = aggregatedResult.gradients
        round.globalLoss = aggregatedResult.averageLoss
        round.endTime = System.currentTimeMillis()
        round.status = RoundStatus.COMPLETED

        // Update participant scores
        updateParticipantScores(updates)

        val convergenceMetric = calculateConvergence()

        return FederatedRoundResult(
            roundId = roundId,
            participantsCount = updates.size,
            aggregatedLoss = aggregatedResult.averageLoss,
            globalModelVersion = globalModel.version,
            convergenceMetric = convergenceMetric,
            executionTime = System.currentTimeMillis() - startTime,
            privacyBudgetUsed = calculatePrivacyBudgetUsed()
        )
    }

    /**
     * Mark [round] FAILED, record its end time and throw an IllegalStateException naming [reason].
     */
    private fun failRound(round: FederatedRound, reason: String): Nothing {
        round.status = RoundStatus.FAILED
        round.endTime = System.currentTimeMillis()
        throw IllegalStateException("Round ${round.roundId} failed: $reason")
    }

    /**
     * Status of the round with [roundId], or null when no such round has started
     */
    fun getRoundStatus(roundId: Int): RoundStatus? = roundHistory.getOrNull(roundId)?.status

    /**
     * Run each selected participant's trainer concurrently and turn its result into the update
     * the server receives: clipped and noised (differential privacy) and, with secure
     * aggregation, masked so that [ModelUpdate.gradients] is empty and only the masked vector
     * (sample-weighted update followed by sample-weighted loss) travels in
     * [ModelUpdate.encryptedPayload]. A participant whose training throws contributes nothing.
     */
    private suspend fun collectLocalUpdates(
        roundId: Int,
        selectedParticipants: List<String>,
        trainerFor: (FederatedParticipant) -> LocalTrainer
    ): List<ModelUpdate> = coroutineScope {
        val weights = globalModel.weights.copyOf()
        val peerKeys = selectedParticipants.associateWith { aggregationClients.getValue(it).publicKey }
        selectedParticipants.mapNotNull { participantId ->
            val participant = participants[participantId] ?: return@mapNotNull null

            async {
                try {
                    val result = trainerFor(participant).train(weights.copyOf(), roundId)
                    val noisyGradients = addDifferentialPrivacyNoise(result.update)

                    if (config.secureAggregationEnabled) {
                        val n = result.sampleCount.toDouble()
                        val plain = DoubleArray(noisyGradients.size + 1) { i ->
                            if (i < noisyGradients.size) n * noisyGradients[i] else n * result.loss
                        }
                        val masked = aggregationClients.getValue(participantId).maskInput(plain, roundId, peerKeys)
                        ModelUpdate(
                            participantId = participantId,
                            roundId = roundId,
                            gradients = FloatArray(0),
                            datasetSize = result.sampleCount,
                            localLoss = Float.NaN,
                            timestamp = System.currentTimeMillis(),
                            encryptedPayload = SecureAggregation.encode(masked)
                        )
                    } else {
                        ModelUpdate(
                            participantId = participantId,
                            roundId = roundId,
                            gradients = noisyGradients,
                            datasetSize = result.sampleCount,
                            localLoss = result.loss,
                            timestamp = System.currentTimeMillis()
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * Sample-weighted average of the updates and losses. With secure aggregation the server
     * only sums the masked payloads (the masks cancel) and divides by the public sample counts.
     */
    private fun aggregateUpdates(updates: List<ModelUpdate>): AggregatedResult {
        if (updates.isEmpty()) {
            return AggregatedResult(FloatArray(0), 0f)
        }

        val totalSamples = updates.sumOf { it.datasetSize }.toDouble()
        require(totalSamples > 0) { "participants reported no samples" }

        if (config.secureAggregationEnabled) {
            val sum = SecureAggregation.aggregate(updates.map { SecureAggregation.decode(requireNotNull(it.encryptedPayload)) })
            val dimensions = sum.size - 1
            return AggregatedResult(
                gradients = FloatArray(dimensions) { i -> (sum[i] / totalSamples).toFloat() },
                averageLoss = (sum[dimensions] / totalSamples).toFloat()
            )
        }

        val dimensions = updates.first().gradients.size
        require(updates.all { it.gradients.size == dimensions }) {
            "participant gradients have differing dimensions"
        }

        // Weighted averaging of gradients
        val aggregatedGradients = FloatArray(dimensions)
        var totalLoss = 0f

        updates.forEach { update ->
            val weight = (update.datasetSize / totalSamples).toFloat()
            for (i in aggregatedGradients.indices) {
                aggregatedGradients[i] += update.gradients[i] * weight
            }
            totalLoss += update.localLoss * weight
        }

        return AggregatedResult(aggregatedGradients, totalLoss)
    }

    /** Gradients and loss averaged over participant updates, weighted by each update's dataset size. */
    data class AggregatedResult(
        val gradients: FloatArray,
        val averageLoss: Float
    )

    /**
     * Apply gradients to weights
     */
    private fun applyGradients(weights: FloatArray, gradients: FloatArray): FloatArray {
        return FloatArray(weights.size) { i ->
            weights[i] - config.learningRate * gradients[i]
        }
    }

    // ============================================
    // DIFFERENTIAL PRIVACY
    // ============================================

    /**
     * Add differential privacy noise to gradients
     *
     * Implements the Gaussian mechanism with gradient clipping
     */
    private fun addDifferentialPrivacyNoise(gradients: FloatArray): FloatArray {
        // Clip gradients to bound sensitivity
        val clippedGradients = clipGradients(gradients, config.clipNorm)

        // Calculate noise scale based on privacy parameters
        val sensitivity = config.clipNorm
        val noiseScale = sensitivity * config.noiseMultiplier

        // Add Gaussian noise
        return FloatArray(clippedGradients.size) { i ->
            clippedGradients[i] + (secureRandom.nextGaussian() * noiseScale).toFloat()
        }
    }

    /**
     * Clip gradients to maximum L2 norm
     */
    private fun clipGradients(gradients: FloatArray, maxNorm: Float): FloatArray {
        val norm = sqrt(gradients.map { it * it }.sum())

        return if (norm > maxNorm) {
            val scale = maxNorm / norm
            FloatArray(gradients.size) { i -> gradients[i] * scale }
        } else {
            gradients.copyOf()
        }
    }

    /**
     * Calculate privacy budget used
     */
    private fun calculatePrivacyBudgetUsed(): Float {
        // Simplified privacy accounting using composition theorem
        val rounds = roundHistory.size
        return (config.differentialPrivacyEpsilon * sqrt(2f * rounds *
            kotlin.math.ln(1f / config.differentialPrivacyDelta)))
    }

    // ============================================
    // CONVERGENCE AND METRICS
    // ============================================

    /**
     * Calculate convergence metric
     */
    private fun calculateConvergence(): Float {
        if (roundHistory.size < 2) return 1.0f

        val recentLosses = completedRounds().takeLast(5).map { it.globalLoss }
        if (recentLosses.size < 2) return 1.0f

        val mean = recentLosses.average().toFloat()
        val variance = recentLosses.map { (it - mean) * (it - mean) }.average().toFloat()

        return sqrt(variance)
    }

    /**
     * Update participant contribution scores
     */
    private suspend fun updateParticipantScores(updates: List<ModelUpdate>) = mutex.withLock {
        updates.forEach { update ->
            participants[update.participantId]?.let { participant ->
                // Score based on data size, consistency, and participation
                val dataSizeScore = update.datasetSize.toFloat() /
                    updates.maxOf { it.datasetSize }
                // Individual losses are hidden under secure aggregation; only data size counts then
                val consistencyScore = if (update.localLoss.isNaN()) dataSizeScore else
                    1f - (update.localLoss / (updates.maxOf { it.localLoss } + 0.001f))

                participant.contributionScore = (participant.contributionScore * 0.9f +
                    (dataSizeScore + consistencyScore) / 2f * 0.1f)
                participant.roundsParticipated++
                participant.localModelVersion = globalModel.version
            }
        }
    }

    // ============================================
    // FULL TRAINING LOOP
    // ============================================

    /**
     * Run [rounds] rounds in which participants train with their own [LocalTrainer]s (see
     * [runFederatedRound] without arguments); failed rounds are skipped.
     */
    suspend fun runFederatedTraining(
        rounds: Int,
        onRoundComplete: ((FederatedRoundResult) -> Unit)? = null
    ): FederatedTrainingResult = runTraining(rounds, onRoundComplete) { runFederatedRound() }

    /**
     * Run complete federated training with one shared training function (see the
     * [runFederatedRound] overload taking a function).
     */
    suspend fun runFederatedTraining(
        rounds: Int,
        localTrainingFn: suspend (FloatArray, Int) -> Pair<FloatArray, Float>,
        onRoundComplete: ((FederatedRoundResult) -> Unit)? = null
    ): FederatedTrainingResult = runTraining(rounds, onRoundComplete) { runFederatedRound(localTrainingFn) }

    private suspend fun runTraining(
        rounds: Int,
        onRoundComplete: ((FederatedRoundResult) -> Unit)?,
        runOne: suspend () -> FederatedRoundResult
    ): FederatedTrainingResult {
        val startTime = System.currentTimeMillis()
        val convergenceHistory = mutableListOf<Float>()
        var completedRounds = 0

        for (round in 0 until rounds) {
            val result = try {
                runOne()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed round is recorded as FAILED in the round history; continue
                continue
            }
            convergenceHistory.add(result.aggregatedLoss)
            onRoundComplete?.invoke(result)
            completedRounds++

            // Stop once the loss has converged
            if (result.convergenceMetric < 0.001f) break
        }

        return FederatedTrainingResult(
            totalRounds = completedRounds,
            finalLoss = convergenceHistory.lastOrNull() ?: Float.MAX_VALUE,
            finalModelVersion = globalModel.version,
            totalParticipants = participants.values.count { it.roundsParticipated > 0 },
            convergenceHistory = convergenceHistory,
            privacyBudgetRemaining = config.differentialPrivacyEpsilon - calculatePrivacyBudgetUsed(),
            executionTime = System.currentTimeMillis() - startTime
        )
    }

    /**
     * Stream training progress
     */
    fun streamFederatedTraining(
        rounds: Int,
        localTrainingFn: suspend (FloatArray, Int) -> Pair<FloatArray, Float>
    ): Flow<FederatedRoundResult> = flow {
        repeat(rounds) {
            try {
                val result = runFederatedRound(localTrainingFn)
                emit(result)

                if (result.convergenceMetric < 0.001f) {
                    return@flow
                }
            } catch (e: Exception) {
                // Skip failed rounds
            }
        }
    }

    // ============================================
    // UTILITY FUNCTIONS
    // ============================================

    /**
     * Generate unique participant ID
     */
    private fun generateParticipantId(name: String): String {
        val timestamp = System.currentTimeMillis()
        val random = secureRandom.nextInt(10000)
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest("$name-$timestamp-$random".toByteArray())
        return hash.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Get training statistics
     */
    fun getTrainingStats(): TrainingStats {
        val completed = completedRounds()
        return TrainingStats(
            totalRounds = roundHistory.size,
            activeParticipants = participants.values.count { it.isActive },
            totalParticipants = participants.size,
            globalModelVersion = globalModel.version,
            averageLoss = if (completed.isEmpty()) 0f else completed.map { it.globalLoss }.average().toFloat(),
            convergenceMetric = calculateConvergence(),
            privacyBudgetUsed = calculatePrivacyBudgetUsed(),
            privacyBudgetRemaining = config.differentialPrivacyEpsilon - calculatePrivacyBudgetUsed(),
            completedRounds = completed.size,
            failedRounds = roundHistory.count { it.status == RoundStatus.FAILED }
        )
    }

    /** Rounds that finished with status COMPLETED, in order. */
    private fun completedRounds(): List<FederatedRound> =
        roundHistory.filter { it.status == RoundStatus.COMPLETED }

    /**
     * Snapshot returned by [getTrainingStats]. [totalRounds] counts every round started, including
     * FAILED ones ([failedRounds]); [averageLoss] is the mean global loss over all COMPLETED rounds
     * (0 when none has completed), and [convergenceMetric] is the standard deviation of the last
     * five completed rounds' losses.
     */
    data class TrainingStats(
        val totalRounds: Int,
        val activeParticipants: Int,
        val totalParticipants: Int,
        val globalModelVersion: Int,
        val averageLoss: Float,
        val convergenceMetric: Float,
        val privacyBudgetUsed: Float,
        val privacyBudgetRemaining: Float,
        val completedRounds: Int = 0,
        val failedRounds: Int = 0
    )

    /**
     * Export model for deployment
     */
    fun exportModel(): ExportedModel {
        return ExportedModel(
            weights = globalModel.weights.copyOf(),
            version = globalModel.version,
            trainingRounds = roundHistory.size,
            participants = participants.values.count { it.roundsParticipated > 0 },
            finalLoss = completedRounds().lastOrNull()?.globalLoss ?: Float.MAX_VALUE,
            exportTime = System.currentTimeMillis()
        )
    }

    /** Copy of the global weights plus version, round and participant counts; [finalLoss] is the last completed round's loss, or Float.MAX_VALUE when no round has completed. */
    data class ExportedModel(
        val weights: FloatArray,
        val version: Int,
        val trainingRounds: Int,
        val participants: Int,
        val finalLoss: Float,
        val exportTime: Long
    )

    /**
     * Reset training state
     */
    suspend fun reset() = mutex.withLock {
        participants.clear()
        trainers.clear()
        aggregationClients.clear()
        roundHistory.clear()
        globalModel.weights = FloatArray(0)
        globalModel.version = 0
        globalModel.updateHistory.clear()
    }
}

/**
 * One aggregation round applied to the global model
 */
data class GlobalModelUpdate(
    val version: Int,
    val timestamp: Long,
    val participants: Int,
    val aggregatedLoss: Float
)
