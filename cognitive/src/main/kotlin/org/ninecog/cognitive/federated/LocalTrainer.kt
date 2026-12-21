package org.ninecog.cognitive.federated

/**
 * A participant's local training step: given the current global weights, compute this
 * participant's update from data it holds itself. Implementations run on (or forward to) the
 * participant's device; the engine only ever sees the returned [LocalTrainingResult].
 */
interface LocalTrainer {
    /** Number of local training samples; used to weight this participant's update. */
    val sampleCount: Int

    /**
     * Train on local data starting from [globalWeights] (a private copy) in round [roundId] and
     * return the update: a vector of the weights' dimension that the server applies as
     * w ← w − learningRate · update.
     */
    suspend fun train(globalWeights: FloatArray, roundId: Int): LocalTrainingResult

    /** Factory for function-backed trainers. */
    companion object {
        /** Trainer with a fixed [sampleCount] whose step is [step] (weights, round) → (update, loss). */
        fun of(sampleCount: Int, step: suspend (FloatArray, Int) -> Pair<FloatArray, Float>): LocalTrainer =
            object : LocalTrainer {
                override val sampleCount: Int = sampleCount
                override suspend fun train(globalWeights: FloatArray, roundId: Int): LocalTrainingResult {
                    val (update, loss) = step(globalWeights, roundId)
                    return LocalTrainingResult(update, loss, sampleCount)
                }
            }
    }
}

/** A participant's update, its local loss at the start weights, and the samples it used. */
class LocalTrainingResult(
    val update: FloatArray,
    val loss: Float,
    val sampleCount: Int
)

/**
 * [LocalTrainer] over a dataset held in this object: runs [localSteps] full-batch gradient-descent
 * steps of size [localLearningRate] on the mean of [lossAndGradient] over [dataset], and returns
 * the pseudo-gradient (w_start − w_local) / [localLearningRate] together with the mean loss at the
 * start weights. With one local step the update is exactly the local mean gradient (FedSGD); with
 * several it is the FedAvg model delta, so a server learning rate equal to [localLearningRate]
 * moves the global model to the average of the participants' local models.
 *
 * [lossAndGradient] returns, for one example and the current weights, the example's loss and its
 * gradient with respect to the weights.
 */
class DatasetTrainer<T>(
    private val dataset: List<T>,
    private val lossAndGradient: (weights: FloatArray, example: T) -> Pair<Float, FloatArray>,
    private val localSteps: Int = 1,
    private val localLearningRate: Float = 0.01f
) : LocalTrainer {

    init {
        require(dataset.isNotEmpty()) { "a participant needs local data" }
        require(localSteps >= 1) { "localSteps must be at least 1" }
        require(localLearningRate > 0f) { "localLearningRate must be positive" }
    }

    override val sampleCount: Int get() = dataset.size

    override suspend fun train(globalWeights: FloatArray, roundId: Int): LocalTrainingResult {
        val weights = globalWeights.copyOf()
        var startLoss = 0f
        repeat(localSteps) { step ->
            val gradient = FloatArray(weights.size)
            var loss = 0f
            dataset.forEach { example ->
                val (l, g) = lossAndGradient(weights, example)
                require(g.size == weights.size) { "gradient dimension ${g.size} != model dimension ${weights.size}" }
                loss += l
                for (i in gradient.indices) gradient[i] += g[i]
            }
            if (step == 0) startLoss = loss / dataset.size
            for (i in weights.indices) weights[i] -= localLearningRate * gradient[i] / dataset.size
        }
        val update = FloatArray(weights.size) { i -> (globalWeights[i] - weights[i]) / localLearningRate }
        return LocalTrainingResult(update, startLoss, dataset.size)
    }
}
