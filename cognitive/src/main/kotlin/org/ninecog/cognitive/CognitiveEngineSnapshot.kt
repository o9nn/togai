package org.ninecog.cognitive

import kotlinx.serialization.Serializable
import org.ninecog.cognitive.hypergraph.HypergraphSnapshot

/**
 * Serialisable state of a [CognitiveEngine], written by [CognitiveEngine.saveState] and read by
 * [CognitiveEngine.restoreState]: the hypergraph (atoms, links, truth and attention values) and
 * the engine's stored tensor fragments (whose tensors need not match their atom's derived tensor,
 * e.g. those added by [CognitiveEngine.addCognitivePrimitive]).
 *
 * Not included, because they are runtime state rebuilt from the hypergraph or by running cycles:
 * the ECAN scheduler's task queue and history, meta-cognitive and evolutionary histories, and
 * verification reports.
 */
@Serializable
data class CognitiveEngineSnapshot(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val hypergraph: HypergraphSnapshot,
    val fragments: List<TensorFragmentRecord> = emptyList()
) {
    /** The engine snapshot format this build writes and reads. */
    companion object {
        /** Version written by [CognitiveEngine.saveState]; loading any other version fails. */
        const val CURRENT_FORMAT_VERSION: Int = 1
    }
}

/**
 * Stored form of a tensor fragment: its id, creation time and the nine tensor components in
 * [CognitiveTensor.toArray] order.
 */
@Serializable
data class TensorFragmentRecord(
    val id: String,
    val timestamp: Long,
    val tensor: List<Float>
)
