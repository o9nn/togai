package org.ninecog.cognitive.distributed

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

import org.ninecog.cognitive.hypergraph.Hypergraph
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.CognitiveTensor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.security.MessageDigest
import kotlin.math.max

/**
 * Distributed Cognitive Synchronization System - Phase 4B
 *
 * Enables peer-to-peer synchronization of cognitive states across multiple devices
 * using Conflict-free Replicated Data Types (CRDTs) for eventual consistency.
 *
 * Features:
 * - Distributed hypergraph synchronization
 * - CRDT-based conflict resolution
 * - Bandwidth-efficient delta synchronization
 * - Eventual consistency guarantees
 * - Network partition tolerance
 *
 * Architecture:
 * ```
 * Device A ←→ Mesh Coordinator ←→ Device B
 *    ↓              ↓                ↓
 * Local CRDT    Sync Protocol    Local CRDT
 * ```
 *
 * Transport: nodes talk HTTP with JSON bodies in [SyncWireFormat]. [connectPeer] posts a handshake
 * to `{endpoint}/sync/handshake` (exchanging node ids and vector clocks), then pulls the peer's full
 * state and pushes the local changes it has not seen. Afterwards local changes are pushed to every
 * connected peer that has an endpoint ([syncWithPeers], also run after each local operation and
 * every [SyncConfig.syncIntervalMs] while [startSync] is active). The receiving side of both
 * endpoints is [handleHandshakeRequest] and [handleSyncRequest], which the mesh server
 * ([org.ninecog.cognitive.api.CognitiveMeshServer]) serves at `/sync/handshake` and `/sync`.
 * [SyncConfig.compressionEnabled] and [SyncConfig.encryptionEnabled] are not implemented: bodies are
 * plain JSON (use an `https://` endpoint behind a TLS proxy for encryption).
 */
class DistributedCognitiveSynchronization(
    private val localNodeId: String,
    private val hypergraph: Hypergraph,
    private val config: SyncConfig = SyncConfig(),
    private val http: okhttp3.OkHttpClient = okhttp3.OkHttpClient()
) {

    // CRDT state for atoms
    private val atomCRDT = LWWElementSet<AtomCRDTEntry>()

    // CRDT state for attention values
    private val attentionCRDT = GCounterMap<String>()

    // Vector clock for causality tracking
    private val vectorClock = VectorClock(localNodeId)

    // Connected peers
    private val connectedPeers = ConcurrentHashMap<String, PeerConnection>()

    // Pending sync operations
    private val pendingSyncs = Channel<SyncOperation>(Channel.BUFFERED)

    // Sync statistics
    private val syncStats = SyncStatistics()

    // Synchronization scope
    private val syncScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var isSyncing = false

    /**
     * Start the synchronization system
     */
    fun startSync(): Boolean {
        if (isSyncing) return false
        isSyncing = true

        // Initialize local CRDT state from hypergraph
        initializeCRDTState()

        // Start sync processing
        syncScope.launch { processSyncOperations() }
        syncScope.launch { periodicSyncBroadcast() }

        return true
    }

    /**
     * Stop the synchronization system
     */
    fun stopSync() {
        isSyncing = false
        syncScope.coroutineContext.cancelChildren()
    }

    /**
     * Connect to the peer [peerId] serving the sync endpoints at base URL [endpoint]: handshake
     * (the peer must identify as [peerId] and speak [SyncWireFormat.PROTOCOL_VERSION]), then pull
     * the peer's full state and push the local state. [localEndpoint] is this node's own base URL,
     * sent in the handshake so the peer can push its changes back; without it, sync from the peer
     * only happens when this node pulls.
     */
    suspend fun connectPeer(peerId: String, endpoint: String, localEndpoint: String? = null): PeerConnectionResult {
        if (connectedPeers[peerId]?.status == ConnectionStatus.CONNECTED && connectedPeers[peerId]?.endpoint == endpoint) {
            return PeerConnectionResult(false, "Peer already connected")
        }

        val connection = PeerConnection(
            peerId = peerId,
            endpoint = endpoint,
            connectedAt = System.currentTimeMillis(),
            lastSyncAt = 0,
            status = ConnectionStatus.CONNECTING
        )

        // Attempt handshake
        val handshakeResult = performHandshake(connection, localEndpoint)
        if (!handshakeResult.success) {
            return PeerConnectionResult(false, "Handshake failed: ${handshakeResult.message}")
        }

        connection.status = ConnectionStatus.CONNECTED
        connection.vectorClockSnapshot = handshakeResult.peerVectorClock
        connectedPeers[peerId] = connection

        // Initial sync: pull the peer's full state, then push everything the peer has not been sent
        val pulled = requestFullSync(connection)
        val pushed = pushDelta(connection)

        return PeerConnectionResult(
            true,
            "Connected to peer $peerId; " +
                (pulled?.let { "merged ${it.mergedCount} operations from its full state" } ?: "full-state pull failed") +
                "; " + (if (pushed) "local state sent" else "sending local state failed")
        )
    }

    /**
     * Receiving side of the handshake (`POST /sync/handshake`): registers the sender as a connected
     * peer (with its [SyncHandshake.endpoint] for pushes back, if any) and its vector clock, and
     * replies with this node's id and vector clock. A handshake with another protocol version or
     * this node's own id is refused (`accepted = false`).
     */
    fun acceptHandshake(handshake: SyncHandshake): SyncHandshake {
        val refusal = when {
            handshake.protocolVersion != SyncWireFormat.PROTOCOL_VERSION ->
                "protocol version ${handshake.protocolVersion} is not ${SyncWireFormat.PROTOCOL_VERSION}"
            handshake.nodeId == localNodeId -> "node id ${handshake.nodeId} is this node's own id"
            else -> null
        }
        if (refusal == null) {
            val clock = with(SyncWireFormat) { handshake.vectorClock.toClock() }
            val existing = connectedPeers[handshake.nodeId]
            val endpoint = handshake.endpoint ?: existing?.endpoint ?: ""
            if (existing != null && existing.endpoint == endpoint) {
                existing.status = ConnectionStatus.CONNECTED
                existing.vectorClockSnapshot = clock
            } else {
                connectedPeers[handshake.nodeId] = PeerConnection(
                    peerId = handshake.nodeId,
                    endpoint = endpoint,
                    connectedAt = System.currentTimeMillis(),
                    lastSyncAt = 0,
                    status = ConnectionStatus.CONNECTED,
                    vectorClockSnapshot = clock
                )
            }
        }
        return SyncHandshake(
            nodeId = localNodeId,
            protocolVersion = SyncWireFormat.PROTOCOL_VERSION,
            vectorClock = with(SyncWireFormat) { vectorClock.copy().toWire() },
            accepted = refusal == null,
            message = refusal ?: "Accepted ${handshake.nodeId}"
        )
    }

    /** [acceptHandshake] for a JSON request body; 400 for a body that is not a [SyncHandshake], 409 when refused. */
    fun handleHandshakeRequest(body: String): SyncHttpReply {
        val handshake = try {
            SyncWireFormat.json.decodeFromString(SyncHandshake.serializer(), body)
        } catch (e: kotlinx.serialization.SerializationException) {
            return SyncHttpReply(400, errorJson("invalid handshake: ${e.message}"))
        } catch (e: IllegalArgumentException) {
            return SyncHttpReply(400, errorJson("invalid handshake: ${e.message}"))
        }
        val reply = acceptHandshake(handshake)
        return SyncHttpReply(if (reply.accepted) 200 else 409, SyncWireFormat.json.encodeToString(SyncHandshake.serializer(), reply))
    }

    /**
     * Receiving side of `POST /sync`: decodes a [SyncMessage]. Sync data is merged with
     * [receiveSyncData] (counting [receivedBytes]) and answered with a [SyncMergeReply] (status 200,
     * or 403 when the sender has not handshaken); a full-sync request from a known peer is answered
     * with [getFullSyncData]. Malformed bodies get 400.
     */
    fun handleSyncRequest(body: String, receivedBytes: Long = body.toByteArray().size.toLong()): SyncHttpReply {
        val message = try {
            SyncWireFormat.json.decodeFromString(SyncMessage.serializer(), body)
        } catch (e: kotlinx.serialization.SerializationException) {
            return SyncHttpReply(400, errorJson("invalid sync message: ${e.message}"))
        } catch (e: IllegalArgumentException) {
            return SyncHttpReply(400, errorJson("invalid sync message: ${e.message}"))
        }
        return when (message.type) {
            SyncMessage.TYPE_SYNC_DATA -> {
                val wire = message.data ?: return SyncHttpReply(400, errorJson("SYNC_DATA without data"))
                val data = try {
                    SyncWireFormat.fromWire(wire)
                } catch (e: IllegalArgumentException) {
                    return SyncHttpReply(400, errorJson("invalid sync data: ${e.message}"))
                }
                val result = receiveSyncData(message.from, data, receivedBytes)
                SyncHttpReply(
                    if (result.success) 200 else 403,
                    SyncWireFormat.json.encodeToString(SyncMergeReply.serializer(), SyncMergeReply(result.success, result.mergedCount, result.message))
                )
            }
            SyncMessage.TYPE_FULL_SYNC_REQUEST ->
                if (connectedPeers.containsKey(message.from)) {
                    SyncHttpReply(200, SyncWireFormat.json.encodeToString(WireSyncData.serializer(), SyncWireFormat.toWire(getFullSyncData())))
                } else {
                    SyncHttpReply(403, errorJson("unknown peer ${message.from}; handshake first"))
                }
            else -> SyncHttpReply(400, errorJson("unknown message type ${message.type}"))
        }
    }

    /**
     * Pushes the local changes each connected peer with an endpoint has not been sent yet (peers in
     * [ConnectionStatus.ERROR] are retried); returns how many peers accepted their delta. Peers that
     * are already up to date count as accepted without a request.
     */
    suspend fun syncWithPeers(): Int =
        connectedPeers.values
            .filter { (it.status == ConnectionStatus.CONNECTED || it.status == ConnectionStatus.ERROR) && it.endpoint.isNotBlank() }
            .count { pushDelta(it) }

    /**
     * Disconnect from a peer
     */
    fun disconnectPeer(peerId: String): Boolean {
        val connection = connectedPeers.remove(peerId) ?: return false
        connection.status = ConnectionStatus.DISCONNECTED
        return true
    }

    /**
     * Add or update an atom locally: it is written to the local hypergraph and the CRDT, and pushed
     * to the peers while syncing. Atoms written to the hypergraph by other means after [startSync]
     * are not synchronized.
     */
    fun localAddAtom(atom: Atom): SyncResult {
        val timestamp = System.currentTimeMillis()
        vectorClock.increment()

        val entry = AtomCRDTEntry(
            atomId = atom.id,
            atom = atom,
            timestamp = timestamp,
            nodeId = localNodeId,
            vectorClock = vectorClock.copy(),
            operation = CRDTOperation.ADD
        )

        atomCRDT.add(entry, timestamp)
        if (!hypergraph.addAtom(atom)) hypergraph.updateAtom(atom)

        // Queue for sync
        if (isSyncing) syncScope.launch {
            pendingSyncs.send(SyncOperation(
                type = SyncOperationType.ATOM_ADD,
                data = entry,
                timestamp = timestamp
            ))
        }

        syncStats.localOperations.incrementAndGet()
        return SyncResult(true, "Atom added and queued for sync")
    }

    /**
     * Remove an atom locally: it is removed from the local hypergraph and tombstoned in the CRDT,
     * and the removal is pushed to the peers while syncing.
     */
    fun localRemoveAtom(atomId: String): SyncResult {
        val timestamp = System.currentTimeMillis()
        vectorClock.increment()

        val entry = AtomCRDTEntry(
            atomId = atomId,
            atom = null,
            timestamp = timestamp,
            nodeId = localNodeId,
            vectorClock = vectorClock.copy(),
            operation = CRDTOperation.REMOVE
        )

        atomCRDT.remove(entry, timestamp)
        hypergraph.removeAtom(atomId)

        if (isSyncing) syncScope.launch {
            pendingSyncs.send(SyncOperation(
                type = SyncOperationType.ATOM_REMOVE,
                data = entry,
                timestamp = timestamp
            ))
        }

        syncStats.localOperations.incrementAndGet()
        return SyncResult(true, "Atom removal queued for sync")
    }

    /**
     * Update attention value (will be synchronized using G-Counter)
     */
    fun localUpdateAttention(atomId: String, delta: Float): SyncResult {
        if (delta <= 0) return SyncResult(false, "Delta must be positive for G-Counter")

        attentionCRDT.increment(atomId, localNodeId, delta)
        vectorClock.increment()

        if (isSyncing) syncScope.launch {
            pendingSyncs.send(SyncOperation(
                type = SyncOperationType.ATTENTION_UPDATE,
                data = AttentionUpdate(atomId, localNodeId, delta),
                timestamp = System.currentTimeMillis()
            ))
        }

        syncStats.localOperations.incrementAndGet()
        return SyncResult(true, "Attention update queued for sync")
    }

    /**
     * Receive and merge sync data from a peer.
     *
     * Every call counts as one received message in [SyncStatistics.messagesReceived] (also when the peer is
     * unknown and the data is rejected). [SyncStatistics.bytesReceived] grows by [receivedBytes] when the
     * transport knows how many bytes it read, otherwise by the size of [syncData] in the wire encoding
     * ([SyncWireFormat.encodeSyncMessage]).
     *
     * Atom operations go through [LWWElementSet.mergeEntry]; each incoming write that is concurrent with a
     * different node's write to the same atom is counted once in [SyncStatistics.conflicts], and in
     * [SyncStatistics.conflictsResolved] when last-writer-wins picks the same winner on every replica.
     * Attention values are per-node grow-only counters, which cannot conflict. The returned merged count only
     * includes operations that changed local state.
     */
    fun receiveSyncData(peerId: String, syncData: SyncData, receivedBytes: Long? = null): MergeResult {
        syncStats.messagesReceived.incrementAndGet()
        syncStats.bytesReceived.addAndGet(
            receivedBytes ?: SyncWireFormat.encodeSyncMessage(syncData.sourceNodeId, syncData).toByteArray().size.toLong()
        )

        val peer = connectedPeers[peerId]
            ?: return MergeResult(false, 0, "Unknown peer")

        var mergedCount = 0

        // Merge atom operations
        syncData.atomOperations.forEach { entry ->
            val outcome = atomCRDT.mergeEntry(entry)
            if (outcome.conflict) syncStats.conflicts.incrementAndGet()
            if (outcome.conflictResolved) syncStats.conflictsResolved.incrementAndGet()
            if (outcome.changed) {
                mergedCount++
                applyAtomOperation(entry)
            }
        }

        // Merge attention updates
        syncData.attentionUpdates.forEach { update ->
            if (attentionCRDT.merge(update.atomId, update.nodeId, update.value)) {
                mergedCount++
            }
        }

        // Update vector clock
        vectorClock.merge(syncData.vectorClock)

        // Update peer connection
        peer.lastSyncAt = System.currentTimeMillis()
        peer.vectorClockSnapshot = syncData.vectorClock

        syncStats.remoteOperations.addAndGet(mergedCount.toLong())
        syncStats.syncCycles.incrementAndGet()

        return MergeResult(true, mergedCount, "Merged $mergedCount operations from $peerId")
    }

    /**
     * Get delta sync data for a peer: atom adds/removals and attention counters that changed locally (including
     * changes merged from other peers) after the local CRDT versions last successfully sent to [peerId]
     * ([PeerConnection.atomVersionSent], [PeerConnection.attentionVersionSent]). Returns null for an unknown peer.
     */
    fun getDeltaSyncData(peerId: String): SyncData? {
        val peer = connectedPeers[peerId] ?: return null

        val atomOps = atomCRDT.getDeltaSince(peer.atomVersionSent)
        val attentionDeltas = attentionCRDT.getDeltaSince(peer.attentionVersionSent).map { it.toAttentionUpdate() }

        return SyncData(
            sourceNodeId = localNodeId,
            atomOperations = atomOps,
            attentionUpdates = attentionDeltas,
            vectorClock = vectorClock.copy(),
            timestamp = System.currentTimeMillis(),
            isDelta = true
        )
    }

    /**
     * Get full sync data (for initial sync): every atom add and removal (tombstone) the set holds, so a peer
     * also learns about deletions, and every attention counter.
     */
    fun getFullSyncData(): SyncData {
        return SyncData(
            sourceNodeId = localNodeId,
            atomOperations = atomCRDT.getDeltaSince(0L),
            attentionUpdates = attentionCRDT.getAllUpdates().map { it.toAttentionUpdate() },
            vectorClock = vectorClock.copy(),
            timestamp = System.currentTimeMillis(),
            isDelta = false
        )
    }

    /**
     * Get current sync status
     */
    fun getSyncStatus(): SyncStatus {
        val connectedPeerCount = connectedPeers.values.count { it.status == ConnectionStatus.CONNECTED }

        return SyncStatus(
            localNodeId = localNodeId,
            isSyncing = isSyncing,
            connectedPeers = connectedPeerCount,
            totalPeers = connectedPeers.size,
            vectorClock = vectorClock.copy(),
            atomCount = atomCRDT.size(),
            attentionEntryCount = attentionCRDT.size(),
            statistics = syncStats.snapshot()
        )
    }

    /**
     * Get convergence status with a peer
     */
    fun getConvergenceStatus(peerId: String): ConvergenceStatus? {
        val peer = connectedPeers[peerId] ?: return null
        val peerClock = peer.vectorClockSnapshot ?: return null

        val localClockHash = vectorClock.hash()
        val peerClockHash = peerClock.hash()

        return ConvergenceStatus(
            peerId = peerId,
            isConverged = localClockHash == peerClockHash,
            localClock = vectorClock.copy(),
            peerClock = peerClock.copy(),
            pendingDeltaCount = atomCRDT.getDeltaSince(peer.atomVersionSent).size,
            lastSyncAt = peer.lastSyncAt
        )
    }

    // ==================== Private Implementation ====================

    /**
     * Initialize CRDT state from existing hypergraph
     */
    private fun initializeCRDTState() {
        val timestamp = System.currentTimeMillis()

        // Add existing atoms to CRDT
        hypergraph.getAllAtoms().forEach { atom ->
            val entry = AtomCRDTEntry(
                atomId = atom.id,
                atom = atom,
                timestamp = timestamp,
                nodeId = localNodeId,
                vectorClock = vectorClock.copy(),
                operation = CRDTOperation.ADD
            )
            atomCRDT.add(entry, timestamp)
        }
    }

    /**
     * Process pending sync operations: each local operation triggers a delta push to the peers
     * (the delta carries the operation together with anything else not yet sent).
     */
    private suspend fun processSyncOperations() {
        while (isSyncing) {
            pendingSyncs.receive()
            syncWithPeers()
        }
    }

    /**
     * Periodic sync broadcast to ensure convergence
     */
    private suspend fun periodicSyncBroadcast() {
        while (isSyncing) {
            delay(config.syncIntervalMs)
            syncWithPeers()
        }
    }

    /**
     * Sends [peer] the delta since the versions it was last sent; true when the peer accepted it or
     * there was nothing to send.
     */
    private suspend fun pushDelta(peer: PeerConnection): Boolean {
        if (peer.endpoint.isBlank()) return false
        // Versions are captured first, so everything up to them is in the delta
        val atomMark = atomCRDT.currentVersion()
        val attentionMark = attentionCRDT.currentVersion()
        val delta = getDeltaSyncData(peer.peerId) ?: return false
        if (delta.atomOperations.isEmpty() && delta.attentionUpdates.isEmpty()) return true
        if (!sendSyncDataToPeer(peer, delta)) return false
        synchronized(peer) {
            peer.atomVersionSent = max(peer.atomVersionSent, atomMark)
            peer.attentionVersionSent = max(peer.attentionVersionSent, attentionMark)
        }
        return true
    }

    /**
     * Apply atom operation to local hypergraph
     */
    private fun applyAtomOperation(entry: AtomCRDTEntry) {
        when (entry.operation) {
            CRDTOperation.ADD -> {
                entry.atom?.let { if (!hypergraph.addAtom(it)) hypergraph.updateAtom(it) }
            }
            CRDTOperation.REMOVE -> {
                hypergraph.removeAtom(entry.atomId)
            }
            CRDTOperation.UPDATE -> {
                entry.atom?.let { hypergraph.updateAtom(it) }
            }
        }
    }

    /**
     * Handshake with the peer: POSTs this node's [SyncHandshake] to `{endpoint}/sync/handshake` and
     * checks the reply names [PeerConnection.peerId], speaks this protocol version and accepted.
     * The reply's vector clock becomes the peer's clock snapshot.
     */
    private suspend fun performHandshake(connection: PeerConnection, localEndpoint: String?): HandshakeResult {
        val request = SyncHandshake(
            nodeId = localNodeId,
            protocolVersion = SyncWireFormat.PROTOCOL_VERSION,
            vectorClock = with(SyncWireFormat) { vectorClock.copy().toWire() },
            endpoint = localEndpoint
        )
        val body = SyncWireFormat.json.encodeToString(SyncHandshake.serializer(), request)
        val reply = post(connection.endpoint, "/sync/handshake", body)
            ?: return HandshakeResult(false, "Peer ${connection.endpoint} unreachable", null)
        val (code, text) = reply
        val handshake = try {
            SyncWireFormat.json.decodeFromString(SyncHandshake.serializer(), text)
        } catch (e: Exception) {
            return HandshakeResult(false, "Peer ${connection.endpoint} answered HTTP $code without a sync handshake", null)
        }
        return when {
            !handshake.accepted || code !in 200..299 ->
                HandshakeResult(false, "Peer refused: ${handshake.message}", null)
            handshake.nodeId != connection.peerId ->
                HandshakeResult(false, "Peer at ${connection.endpoint} is ${handshake.nodeId}, not ${connection.peerId}", null)
            handshake.protocolVersion != SyncWireFormat.PROTOCOL_VERSION ->
                HandshakeResult(false, "Peer speaks protocol ${handshake.protocolVersion}", null)
            else -> HandshakeResult(
                true,
                "Handshake with ${handshake.nodeId} at ${connection.endpoint}",
                with(SyncWireFormat) { handshake.vectorClock.toClock() }
            )
        }
    }

    /** Pulls the peer's full state with a [SyncMessage.TYPE_FULL_SYNC_REQUEST] and merges it; null if that failed. */
    private suspend fun requestFullSync(peer: PeerConnection): MergeResult? {
        val request = SyncMessage(localNodeId, SyncMessage.TYPE_FULL_SYNC_REQUEST, System.currentTimeMillis())
        val (code, text) = post(peer.endpoint, "/sync", SyncWireFormat.json.encodeToString(SyncMessage.serializer(), request))
            ?: return null
        if (code !in 200..299) return null
        val data = try {
            SyncWireFormat.fromWire(SyncWireFormat.json.decodeFromString(WireSyncData.serializer(), text))
        } catch (e: Exception) {
            return null
        }
        return receiveSyncData(peer.peerId, data, text.toByteArray().size.toLong())
    }

    /**
     * Send sync data to peer as a [SyncMessage]; true if the peer merged it. Only delivered messages
     * are counted in [SyncStatistics.messagesSent] and [SyncStatistics.bytesSent]; a failed delivery
     * marks the peer [ConnectionStatus.ERROR] until a later one succeeds.
     */
    private suspend fun sendSyncDataToPeer(peer: PeerConnection, data: SyncData): Boolean {
        val body = SyncWireFormat.encodeSyncMessage(localNodeId, data)
        val reply = post(peer.endpoint, "/sync", body)
        val accepted = reply != null && reply.first in 200..299
        if (accepted) {
            syncStats.messagesSent.incrementAndGet()
            syncStats.bytesSent.addAndGet(body.toByteArray().size.toLong())
            peer.status = ConnectionStatus.CONNECTED
        } else {
            peer.status = ConnectionStatus.ERROR
        }
        return accepted
    }

    /** POSTs JSON [body] to [path] under [endpoint]; the status code and response text, or null on an I/O error. */
    private suspend fun post(endpoint: String, path: String, body: String): Pair<Int, String>? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val base = if ("://" in endpoint) endpoint else "http://$endpoint"
            val request = okhttp3.Request.Builder().url("${base.trimEnd('/')}$path")
                .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            try {
                http.newCall(request).execute().use { response -> response.code to (response.body?.string() ?: "") }
            } catch (e: java.io.IOException) {
                null
            } catch (e: IllegalArgumentException) {
                null // malformed endpoint URL
            }
        }

    private fun errorJson(message: String): String =
        kotlinx.serialization.json.JsonObject(mapOf("error" to kotlinx.serialization.json.JsonPrimitive(message))).toString()
}

/** Status code and JSON body that the HTTP transport should send back for a sync request. */
data class SyncHttpReply(val status: Int, val body: String)

// ==================== CRDT Implementations ====================

/**
 * Last-Writer-Wins Element Set CRDT
 *
 * Provides add/remove semantics with timestamp-based conflict resolution.
 * Concurrent adds and removes are resolved by timestamp - later wins.
 *
 * Every write that changes the set (add or removal) is stamped with a local, monotonically increasing
 * version, which [getDeltaSince] uses to return the changes after a given point.
 */
class LWWElementSet<T : CRDTEntry> {
    private class Versioned<T>(val entry: T, val timestamp: Long, val version: Long)

    private val addSet = ConcurrentHashMap<String, Versioned<T>>()
    private val removeSet = ConcurrentHashMap<String, Versioned<T>>()
    private val versionCounter = AtomicLong(0)
    // (id, node, timestamp) of incoming writes already counted as conflicts, so re-delivery is not recounted
    private val countedConflicts = ConcurrentHashMap.newKeySet<Triple<String, String, Long>>()

    /**
     * Adds [entry] if no entry with its id exists or the stored one has an older [timestamp]; returns true if the set changed.
     */
    @Synchronized
    fun add(entry: T, timestamp: Long): Boolean {
        val existing = addSet[entry.id]
        if (existing == null || existing.timestamp < timestamp) {
            addSet[entry.id] = Versioned(entry, timestamp, versionCounter.incrementAndGet())
            return true
        }
        return false
    }

    /**
     * Marks [entry] as removed at [timestamp] if it was added earlier than [timestamp] and no later removal exists; returns true if the remove set changed.
     * The removal entry itself is kept (as a tombstone) so it can be sent to peers by [getDeltaSince].
     */
    @Synchronized
    fun remove(entry: T, timestamp: Long): Boolean {
        val addTimestamp = addSet[entry.id]?.timestamp ?: return false
        val existingRemove = removeSet[entry.id]

        if (timestamp > addTimestamp && (existingRemove == null || existingRemove.timestamp < timestamp)) {
            removeSet[entry.id] = Versioned(entry, timestamp, versionCounter.incrementAndGet())
            return true
        }
        return false
    }

    /**
     * Applies a remote entry: an entry whose [CRDTEntry.isRemoval] is true goes to [remove], anything else to [add], using the entry's own timestamp.
     */
    fun merge(entry: T): Boolean = mergeEntry(entry).changed

    /**
     * Like [merge], but also reports whether the incoming write conflicted with the local state.
     *
     * A conflict is an incoming write from a different node than the latest local write to the same id, where
     * the two writes are concurrent: neither vector clock happens before the other, or (when either entry has
     * no [CRDTEntry.causalClock]) there is no causal information to order them. A given incoming write is
     * reported as a conflict only the first time it is merged. The conflict counts as resolved when the
     * last-writer-wins rule picks the same winner on every replica, which holds unless both writes are adds
     * with the same timestamp (each replica then keeps the add it saw first).
     */
    @Synchronized
    fun mergeEntry(entry: T): LWWMergeOutcome {
        val latest = latestWrite(entry.id)
        val isConflict = latest != null &&
            latest.entry.nodeId != entry.nodeId &&
            areConcurrent(latest.entry, entry) &&
            countedConflicts.add(Triple(entry.id, entry.nodeId, entry.timestamp))
        val resolved = isConflict &&
            (latest!!.timestamp != entry.timestamp || latest.entry.isRemoval || entry.isRemoval)

        val changed = if (entry.isRemoval) remove(entry, entry.timestamp) else add(entry, entry.timestamp)
        return LWWMergeOutcome(changed = changed, conflict = isConflict, conflictResolved = resolved)
    }

    /**
     * Returns the entry with [id] unless it is missing or its latest removal is not older than its add.
     */
    fun lookup(id: String): T? {
        val addEntry = addSet[id] ?: return null
        val removeTimestamp = removeSet[id]?.timestamp

        return if (removeTimestamp == null || addEntry.timestamp > removeTimestamp) {
            addEntry.entry
        } else {
            null
        }
    }

    /** Returns every entry whose add timestamp is later than its removal timestamp, if any. */
    fun getAllEntries(): List<T> {
        return addSet.values
            .filter { versioned ->
                val removeTs = removeSet[versioned.entry.id]?.timestamp
                removeTs == null || versioned.timestamp > removeTs
            }
            .map { it.entry }
    }

    /**
     * Returns the writes that changed this set after local version [sinceVersion], in the order they were applied:
     * the stored add entry for each id added or re-added, and the removal entry for each id removed.
     *
     * Removals are included because a peer can only learn about a deletion from its tombstone; an id that was
     * added and then removed after [sinceVersion] yields both its add and its removal, so a peer applying them in
     * order ends with the id removed. Works for any [CRDTEntry] type. `getDeltaSince(0)` returns the whole state.
     */
    fun getDeltaSince(sinceVersion: Long): List<T> {
        return (addSet.values + removeSet.values)
            .filter { it.version > sinceVersion }
            .sortedBy { it.version }
            .map { it.entry }
    }

    /** Version of the most recent write that changed this set (0 if none). */
    fun currentVersion(): Long = versionCounter.get()

    /** Number of entries currently visible via [getAllEntries]. */
    fun size(): Int = getAllEntries().size

    private fun latestWrite(id: String): Versioned<T>? {
        val added = addSet[id]
        val removed = removeSet[id]
        return when {
            added == null -> removed
            removed == null -> added
            removed.timestamp >= added.timestamp -> removed
            else -> added
        }
    }

    private fun areConcurrent(a: CRDTEntry, b: CRDTEntry): Boolean {
        val clockA = a.causalClock ?: return true
        val clockB = b.causalClock ?: return true
        return !clockA.happensBefore(clockB) && !clockB.happensBefore(clockA)
    }
}

/** Result of [LWWElementSet.mergeEntry]. */
data class LWWMergeOutcome(
    /** True if the set changed. */
    val changed: Boolean,
    /** True if the incoming write was a newly seen concurrent write from another node. */
    val conflict: Boolean,
    /** True if [conflict] and last-writer-wins resolves it the same way on every replica. */
    val conflictResolved: Boolean
)

/**
 * G-Counter Map CRDT
 *
 * A grow-only counter per key, with per-node increments.
 * Supports positive increments only - values can only increase.
 *
 * Every change to a (key, node) counter, whether from a local [increment] or a [merge] that raised it, is
 * stamped with a local, monotonically increasing version used by [getDeltaSince].
 */
class GCounterMap<K> {
    // Map of key -> (nodeId -> value)
    private val counters = ConcurrentHashMap<K, ConcurrentHashMap<String, Float>>()
    // Map of key -> (nodeId -> local version of the last change)
    private val versions = ConcurrentHashMap<K, ConcurrentHashMap<String, Long>>()
    private val versionCounter = AtomicLong(0)

    /**
     * Adds [delta] to the counter for [key] on [nodeId] and stamps that pair with a new local version.
     *
     * @throws IllegalArgumentException if [delta] is not positive.
     */
    @Synchronized
    fun increment(key: K, nodeId: String, delta: Float) {
        require(delta > 0) { "G-Counter only supports positive increments" }

        val nodeCounters = counters.getOrPut(key) { ConcurrentHashMap() }
        nodeCounters.merge(nodeId, delta) { old, new -> old + new }
        versions.getOrPut(key) { ConcurrentHashMap() }[nodeId] = versionCounter.incrementAndGet()
    }

    /**
     * Merges a remote per-node value for [key], keeping the larger of the local and remote values.
     *
     * Returns true (and stamps a new local version, so the change appears in [getDeltaSince]) only if the
     * remote value was larger than the local one.
     */
    @Synchronized
    fun merge(key: K, nodeId: String, value: Float): Boolean {
        val nodeCounters = counters.getOrPut(key) { ConcurrentHashMap() }
        val current = nodeCounters[nodeId]
        if (current != null && current >= value) return false
        nodeCounters[nodeId] = value
        versions.getOrPut(key) { ConcurrentHashMap() }[nodeId] = versionCounter.incrementAndGet()
        return true
    }

    /** Sum of all per-node counters for [key], or 0 if the key is unknown. */
    fun value(key: K): Float {
        return counters[key]?.values?.sum() ?: 0f
    }

    /** Returns one [CounterUpdate] per (key, node) counter, keeping the key's own type. */
    fun getAllUpdates(): List<CounterUpdate<K>> {
        val updates = mutableListOf<CounterUpdate<K>>()
        counters.forEach { (key, nodeCounters) ->
            nodeCounters.forEach { (nodeId, value) ->
                updates.add(CounterUpdate(key, nodeId, value))
            }
        }
        return updates
    }

    /**
     * Returns the (key, node) counters changed after local version [sinceVersion], by local increments or by
     * merges that raised them. `getDeltaSince(0)` returns every counter.
     */
    fun getDeltaSince(sinceVersion: Long): List<CounterUpdate<K>> {
        val updates = mutableListOf<CounterUpdate<K>>()
        counters.forEach { (key, nodeCounters) ->
            nodeCounters.forEach { (nodeId, value) ->
                val version = versions[key]?.get(nodeId) ?: 0L
                if (version > sinceVersion) {
                    updates.add(CounterUpdate(key, nodeId, value))
                }
            }
        }
        return updates
    }

    /** Version of the most recent counter change (0 if none). */
    fun currentVersion(): Long = versionCounter.get()

    /** Number of distinct keys tracked. */
    fun size(): Int = counters.size
}

/** One node's value of a [GCounterMap] counter. */
data class CounterUpdate<K>(
    val key: K,
    val nodeId: String,
    val value: Float
)

/**
 * Vector Clock for causality tracking
 */
class VectorClock(private val localNodeId: String) {
    private val clock = ConcurrentHashMap<String, Long>()

    init {
        clock[localNodeId] = 0L
    }

    /** Id of the node that owns (increments) this clock. */
    val nodeId: String get() = localNodeId

    /** Snapshot of every node's logical time in this clock. */
    fun times(): Map<String, Long> = HashMap(clock)

    /** Factory for clocks received from other nodes. */
    companion object {
        /** A clock owned by [nodeId] holding [times] (the owner's time is 0 when absent). */
        fun of(nodeId: String, times: Map<String, Long>): VectorClock {
            val restored = VectorClock(nodeId)
            restored.clock.putAll(times)
            return restored
        }
    }

    /** Increments the local node's logical time by one. */
    fun increment() {
        clock.merge(localNodeId, 1L) { old, _ -> old + 1 }
    }

    /** Logical time recorded for [nodeId], or 0 if unknown. */
    fun getTime(nodeId: String): Long = clock[nodeId] ?: 0L

    /** Takes the per-node maximum of this clock and [other], in place. */
    fun merge(other: VectorClock) {
        other.clock.forEach { (nodeId, time) ->
            clock.merge(nodeId, time) { old, new -> max(old, new) }
        }
    }

    /**
     * True if every node's time in this clock is less than or equal to [other]'s and at least one is strictly less.
     */
    fun happensBefore(other: VectorClock): Boolean {
        var atLeastOneLess = false
        val allNodeIds = clock.keys + other.clock.keys

        for (nodeId in allNodeIds) {
            val thisTime = clock[nodeId] ?: 0L
            val otherTime = other.clock[nodeId] ?: 0L

            if (thisTime > otherTime) return false
            if (thisTime < otherTime) atLeastOneLess = true
        }

        return atLeastOneLess
    }

    /** Returns an independent copy with the same node id and times. */
    fun copy(): VectorClock {
        val copied = VectorClock(localNodeId)
        copied.clock.putAll(clock)
        return copied
    }

    /** First 16 hex characters of the SHA-256 of the node-sorted `node:time` entries. */
    fun hash(): String {
        val sorted = clock.entries.sortedBy { it.key }
        val data = sorted.joinToString(",") { "${it.key}:${it.value}" }
        return MessageDigest.getInstance("SHA-256")
            .digest(data.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)
    }

    override fun toString(): String = clock.toString()
}

// ==================== Data Classes ====================

/**
 * Sync configuration. [syncIntervalMs] is the period of the delta push while syncing;
 * [maxBatchSize], [compressionEnabled], [encryptionEnabled], [maxRetries] and [retryDelayMs] are
 * not used by the implementation (deltas are sent whole, as plain JSON, and a failed push is
 * retried on the next interval).
 */
data class SyncConfig(
    val syncIntervalMs: Long = 5000,
    val maxBatchSize: Int = 100,
    val compressionEnabled: Boolean = true,
    val encryptionEnabled: Boolean = true,
    val maxRetries: Int = 3,
    val retryDelayMs: Long = 1000
)

/**
 * Base interface for CRDT entries
 */
interface CRDTEntry {
    /** Key used to identify the entry in a CRDT set. */
    val id: String
    /** Wall-clock time in milliseconds used for last-writer-wins comparison. */
    val timestamp: Long
    /** Id of the node that produced the entry. */
    val nodeId: String
    /** True if this entry records a removal; [LWWElementSet.merge] then applies it as a remove. */
    val isRemoval: Boolean get() = false
    /** Vector clock of the write, if the entry carries one; used to tell concurrent writes from ordered ones. */
    val causalClock: VectorClock? get() = null
}

/**
 * Atom CRDT entry
 */
data class AtomCRDTEntry(
    val atomId: String,
    val atom: Atom?,
    override val timestamp: Long,
    override val nodeId: String,
    val vectorClock: VectorClock,
    val operation: CRDTOperation
) : CRDTEntry {
    override val id: String get() = atomId
    override val isRemoval: Boolean get() = operation == CRDTOperation.REMOVE
    override val causalClock: VectorClock? get() = vectorClock
}

/**
 * CRDT operations
 */
enum class CRDTOperation {
    ADD,
    REMOVE,
    UPDATE
}

/**
 * Attention update record
 */
data class AttentionUpdate(
    val atomId: String,
    val nodeId: String,
    val value: Float
)

private fun CounterUpdate<String>.toAttentionUpdate() = AttentionUpdate(key, nodeId, value)

/**
 * Peer connection. [endpoint] is the peer's sync base URL; it is empty for a peer that handshook
 * with this node without giving an endpoint, which can send sync data but is never pushed to.
 */
data class PeerConnection(
    val peerId: String,
    val endpoint: String,
    val connectedAt: Long,
    var lastSyncAt: Long,
    var status: ConnectionStatus,
    var vectorClockSnapshot: VectorClock? = null,
    /** Highest local [LWWElementSet] version successfully sent to this peer in a delta. */
    var atomVersionSent: Long = 0L,
    /** Highest local [GCounterMap] version successfully sent to this peer in a delta. */
    var attentionVersionSent: Long = 0L
)

/**
 * Connection status
 */
enum class ConnectionStatus {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    ERROR
}

/**
 * Sync operation
 */
data class SyncOperation(
    val type: SyncOperationType,
    val data: Any,
    val timestamp: Long
)

/**
 * Sync operation types
 */
enum class SyncOperationType {
    ATOM_ADD,
    ATOM_REMOVE,
    ATTENTION_UPDATE,
    FULL_SYNC_REQUEST,
    DELTA_SYNC
}

/**
 * Sync data package
 */
data class SyncData(
    val sourceNodeId: String,
    val atomOperations: List<AtomCRDTEntry>,
    val attentionUpdates: List<AttentionUpdate>,
    val vectorClock: VectorClock,
    val timestamp: Long,
    val isDelta: Boolean
)

/**
 * Full sync request
 */
data class FullSyncRequest(
    val requestingNodeId: String,
    val currentClock: VectorClock
)

/**
 * Sync result
 */
data class SyncResult(
    val success: Boolean,
    val message: String
)

/**
 * Merge result
 */
data class MergeResult(
    val success: Boolean,
    val mergedCount: Int,
    val message: String
)

/**
 * Peer connection result
 */
data class PeerConnectionResult(
    val success: Boolean,
    val message: String
)

/**
 * Handshake result
 */
data class HandshakeResult(
    val success: Boolean,
    val message: String,
    val peerVectorClock: VectorClock?
)

/**
 * Sync status
 */
data class SyncStatus(
    val localNodeId: String,
    val isSyncing: Boolean,
    val connectedPeers: Int,
    val totalPeers: Int,
    val vectorClock: VectorClock,
    val atomCount: Int,
    val attentionEntryCount: Int,
    val statistics: SyncStatisticsSnapshot
)

/**
 * Convergence status with a peer
 */
data class ConvergenceStatus(
    val peerId: String,
    val isConverged: Boolean,
    val localClock: VectorClock,
    val peerClock: VectorClock,
    val pendingDeltaCount: Int,
    val lastSyncAt: Long
)

/**
 * Sync statistics
 */
class SyncStatistics {
    /** Local atom add/remove and attention updates performed on this node. */
    val localOperations = AtomicLong(0)
    /** Operations from peers that changed local state in `receiveSyncData`. */
    val remoteOperations = AtomicLong(0)
    /** Number of `receiveSyncData` calls that found a known peer. */
    val syncCycles = AtomicLong(0)
    /** Sync messages posted to peers that got a successful HTTP response. */
    val messagesSent = AtomicLong(0)
    /** Sync messages handed to `receiveSyncData`, including ones from unknown peers that were rejected. */
    val messagesReceived = AtomicLong(0)
    /** Total request body bytes of successfully posted sync messages. */
    val bytesSent = AtomicLong(0)
    /** Bytes of received sync messages: the transport-reported size, or the size in this module's wire encoding. */
    val bytesReceived = AtomicLong(0)
    /** Incoming atom writes that were concurrent with a different node's write to the same atom (each counted once). */
    val conflicts = AtomicLong(0)
    /** Conflicts for which last-writer-wins picks the same winner on every replica (all but equal-timestamp add/add ties). */
    val conflictsResolved = AtomicLong(0)

    /**
     * Reads the current value of each counter into a [SyncStatisticsSnapshot]; counters are read one by one, not atomically as a group.
     */
    fun snapshot(): SyncStatisticsSnapshot = SyncStatisticsSnapshot(
        localOperations = localOperations.get(),
        remoteOperations = remoteOperations.get(),
        syncCycles = syncCycles.get(),
        messagesSent = messagesSent.get(),
        messagesReceived = messagesReceived.get(),
        bytesSent = bytesSent.get(),
        bytesReceived = bytesReceived.get(),
        conflicts = conflicts.get(),
        conflictsResolved = conflictsResolved.get()
    )
}

/**
 * Sync statistics snapshot
 */
data class SyncStatisticsSnapshot(
    val localOperations: Long,
    val remoteOperations: Long,
    val syncCycles: Long,
    val messagesSent: Long,
    val messagesReceived: Long,
    val bytesSent: Long,
    val bytesReceived: Long,
    val conflicts: Long,
    val conflictsResolved: Long
)
