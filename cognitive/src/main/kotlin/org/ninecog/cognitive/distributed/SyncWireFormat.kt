package org.ninecog.cognitive.distributed

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.AttentionValue
import org.ninecog.cognitive.hypergraph.TruthValue

/**
 * JSON wire format of the distributed sync protocol, spoken between
 * [DistributedCognitiveSynchronization] nodes over HTTP:
 *
 * - `POST {peer}/sync/handshake` with a [SyncHandshake] from the connecting node; the peer answers
 *   with its own [SyncHandshake] (node id and vector clock) and from then on accepts sync data from
 *   the connecting node.
 * - `POST {peer}/sync` with a [SyncMessage]: [SyncMessage.TYPE_SYNC_DATA] carries [SyncMessage.data]
 *   and is answered with a [SyncMergeReply]; [SyncMessage.TYPE_FULL_SYNC_REQUEST] is answered with the
 *   peer's full state as a [WireSyncData].
 *
 * The mesh server ([org.ninecog.cognitive.api.CognitiveMeshServer]) serves both endpoints for the
 * node it is given.
 */
object SyncWireFormat {
    /** Version of this protocol; a handshake with another version is refused. */
    const val PROTOCOL_VERSION: Int = 1

    /** JSON settings for every sync message. */
    val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** [data] as a [WireSyncData]. */
    fun toWire(data: SyncData): WireSyncData = WireSyncData(
        sourceNodeId = data.sourceNodeId,
        atomOperations = data.atomOperations.map { it.toWire() },
        attentionUpdates = data.attentionUpdates.map { WireAttentionUpdate(it.atomId, it.nodeId, it.value) },
        vectorClock = data.vectorClock.toWire(),
        timestamp = data.timestamp,
        isDelta = data.isDelta
    )

    /**
     * [wire] as [SyncData].
     *
     * @throws IllegalArgumentException for an unknown atom type or CRDT operation.
     */
    fun fromWire(wire: WireSyncData): SyncData = SyncData(
        sourceNodeId = wire.sourceNodeId,
        atomOperations = wire.atomOperations.map { it.toEntry() },
        attentionUpdates = wire.attentionUpdates.map { AttentionUpdate(it.atomId, it.nodeId, it.value) },
        vectorClock = wire.vectorClock.toClock(),
        timestamp = wire.timestamp,
        isDelta = wire.isDelta
    )

    /** [data] in a [SyncMessage.TYPE_SYNC_DATA] message from [from], encoded as JSON. */
    fun encodeSyncMessage(from: String, data: SyncData): String =
        json.encodeToString(SyncMessage(from, SyncMessage.TYPE_SYNC_DATA, data.timestamp, toWire(data)))

    private fun AtomCRDTEntry.toWire() = WireAtomEntry(
        atomId = atomId,
        atom = atom?.let {
            WireAtom(it.id, it.type.name, it.name, it.truthValue.strength, it.truthValue.confidence,
                it.attentionValue.sti, it.attentionValue.lti)
        },
        timestamp = timestamp,
        nodeId = nodeId,
        vectorClock = vectorClock.toWire(),
        operation = operation.name
    )

    private fun WireAtomEntry.toEntry() = AtomCRDTEntry(
        atomId = atomId,
        atom = atom?.let {
            Atom(it.id, AtomType.valueOf(it.type), it.name, TruthValue(it.strength, it.confidence), AttentionValue(it.sti, it.lti))
        },
        timestamp = timestamp,
        nodeId = nodeId,
        vectorClock = vectorClock.toClock(),
        operation = CRDTOperation.valueOf(operation)
    )

    /** [this] clock as a [WireVectorClock]. */
    fun VectorClock.toWire(): WireVectorClock = WireVectorClock(nodeId, times())

    /** [this] as a [VectorClock] owned by its node id. */
    fun WireVectorClock.toClock(): VectorClock = VectorClock.of(nodeId, times)
}

/** A vector clock on the wire: the owning node and the logical time of every node it knows. */
@Serializable
data class WireVectorClock(val nodeId: String, val times: Map<String, Long>)

/** An atom on the wire; [type] is an [AtomType] name. */
@Serializable
data class WireAtom(
    val id: String,
    val type: String,
    val name: String,
    val strength: Float,
    val confidence: Float,
    val sti: Float,
    val lti: Float
)

/** An [AtomCRDTEntry] on the wire; [operation] is a [CRDTOperation] name and [atom] is null for removals. */
@Serializable
data class WireAtomEntry(
    val atomId: String,
    val atom: WireAtom?,
    val timestamp: Long,
    val nodeId: String,
    val vectorClock: WireVectorClock,
    val operation: String
)

/** One node's G-Counter value for an atom's attention. */
@Serializable
data class WireAttentionUpdate(val atomId: String, val nodeId: String, val value: Float)

/** [SyncData] on the wire. */
@Serializable
data class WireSyncData(
    val sourceNodeId: String,
    val atomOperations: List<WireAtomEntry>,
    val attentionUpdates: List<WireAttentionUpdate>,
    val vectorClock: WireVectorClock,
    val timestamp: Long,
    val isDelta: Boolean
)

/**
 * Handshake sent by a connecting node and returned by the peer: the sender's node id, protocol
 * version and current vector clock. [endpoint] is the base URL where the sender itself serves
 * `/sync` (null when it accepts no inbound sync); [accepted] and [message] are set in replies.
 */
@Serializable
data class SyncHandshake(
    val nodeId: String,
    val protocolVersion: Int,
    val vectorClock: WireVectorClock,
    val endpoint: String? = null,
    val accepted: Boolean = true,
    val message: String = ""
)

/** Envelope posted to `/sync`: sender, message [type] and, for [TYPE_SYNC_DATA], the [data]. */
@Serializable
data class SyncMessage(
    val from: String,
    val type: String,
    val timestamp: Long,
    val data: WireSyncData? = null
) {
    /** Message types. */
    companion object {
        /** Sync data to merge; answered with a [SyncMergeReply]. */
        const val TYPE_SYNC_DATA = "SYNC_DATA"

        /** Request for the peer's full state; answered with a [WireSyncData]. */
        const val TYPE_FULL_SYNC_REQUEST = "FULL_SYNC_REQUEST"
    }
}

/** Reply to a [SyncMessage.TYPE_SYNC_DATA] message: the receiver's [MergeResult]. */
@Serializable
data class SyncMergeReply(val success: Boolean, val mergedCount: Int, val message: String)
