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
 */
class DistributedCognitiveSynchronization(
    private val localNodeId: String,
    private val hypergraph: Hypergraph,
    private val config: SyncConfig = SyncConfig()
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
     * Connect to a peer node
     */
    suspend fun connectPeer(peerId: String, endpoint: String): PeerConnectionResult {
        if (connectedPeers.containsKey(peerId)) {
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
        val handshakeResult = performHandshake(connection)
        if (!handshakeResult.success) {
            return PeerConnectionResult(false, "Handshake failed: ${handshakeResult.message}")
        }

        connection.status = ConnectionStatus.CONNECTED
        connection.vectorClockSnapshot = handshakeResult.peerVectorClock
        connectedPeers[peerId] = connection

        // Trigger initial sync
        requestFullSync(peerId)

        return PeerConnectionResult(true, "Connected to peer $peerId")
    }

    /**
     * Disconnect from a peer
     */
    fun disconnectPeer(peerId: String): Boolean {
        val connection = connectedPeers.remove(peerId) ?: return false
        connection.status = ConnectionStatus.DISCONNECTED
        return true
    }

    /**
     * Add or update an atom locally (will be synchronized)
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

        // Queue for sync
        syncScope.launch {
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
     * Remove an atom locally (will be synchronized)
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

        syncScope.launch {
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

        syncScope.launch {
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
     * transport knows how many bytes it read, otherwise by the size of [syncData] in this class's own wire
     * encoding (the JSON envelope that [postToPeer] sends).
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
            receivedBytes ?: encodeMessage(
                syncData.sourceNodeId, "SYNC_DATA", syncData.timestamp, syncData.toString()
            ).size.toLong()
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
     * Process pending sync operations
     */
    private suspend fun processSyncOperations() {
        while (isSyncing) {
            val operation = pendingSyncs.receive()

            // Broadcast to all connected peers
            connectedPeers.values
                .filter { it.status == ConnectionStatus.CONNECTED }
                .forEach { peer ->
                    sendToPeer(peer, operation)
                }
        }
    }

    /**
     * Periodic sync broadcast to ensure convergence
     */
    private suspend fun periodicSyncBroadcast() {
        while (isSyncing) {
            delay(config.syncIntervalMs)

            connectedPeers.values
                .filter { it.status == ConnectionStatus.CONNECTED }
                .forEach { peer ->
                    // Versions are captured first, so everything up to them is in the delta
                    val atomMark = atomCRDT.currentVersion()
                    val attentionMark = attentionCRDT.currentVersion()
                    val delta = getDeltaSyncData(peer.peerId)
                    if (delta != null &&
                        (delta.atomOperations.isNotEmpty() || delta.attentionUpdates.isNotEmpty()) &&
                        sendSyncDataToPeer(peer, delta)
                    ) {
                        peer.atomVersionSent = max(peer.atomVersionSent, atomMark)
                        peer.attentionVersionSent = max(peer.attentionVersionSent, attentionMark)
                    }
                }
        }
    }

    /**
     * Apply atom operation to local hypergraph
     */
    private fun applyAtomOperation(entry: AtomCRDTEntry) {
        when (entry.operation) {
            CRDTOperation.ADD -> {
                entry.atom?.let { hypergraph.addAtom(it) }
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
     * Perform handshake with peer
     */
    private suspend fun performHandshake(connection: PeerConnection): HandshakeResult {
        // Confirm the peer endpoint is actually reachable before treating it as connected
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val uri = java.net.URI(if ("://" in connection.endpoint) connection.endpoint else "tcp://${connection.endpoint}")
                val port = if (uri.port > 0) uri.port else when (uri.scheme) { "https", "wss" -> 443; else -> 80 }
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(uri.host, port), 3000) }
                HandshakeResult(
                    success = true,
                    message = "Peer reachable at ${uri.host}:$port",
                    peerVectorClock = VectorClock(connection.peerId)
                )
            } catch (e: Exception) {
                HandshakeResult(
                    success = false,
                    message = "Peer ${connection.endpoint} unreachable: ${e.message}",
                    peerVectorClock = VectorClock(connection.peerId)
                )
            }
        }
    }

    /**
     * Request full sync from peer
     */
    private fun requestFullSync(peerId: String) {
        syncScope.launch {
            pendingSyncs.send(SyncOperation(
                type = SyncOperationType.FULL_SYNC_REQUEST,
                data = FullSyncRequest(localNodeId, vectorClock.copy()),
                timestamp = System.currentTimeMillis()
            ))
        }
    }

    /**
     * Send operation to peer: HTTP POST to `{endpoint}/sync`. Only delivered messages are counted.
     */
    private suspend fun sendToPeer(peer: PeerConnection, operation: SyncOperation) {
        postToPeer(peer, operation.type.name, operation.timestamp, operation.data.toString())
    }

    /**
     * Send sync data to peer; true if the peer accepted it.
     */
    private suspend fun sendSyncDataToPeer(peer: PeerConnection, data: SyncData): Boolean {
        return postToPeer(peer, "SYNC_DATA", System.currentTimeMillis(), data.toString())
    }

    private val http by lazy { okhttp3.OkHttpClient() }

    /** JSON envelope used on the wire for every sync message. */
    private fun encodeMessage(from: String, type: String, timestamp: Long, payload: String): ByteArray =
        kotlinx.serialization.json.buildJsonObject {
            put("from", kotlinx.serialization.json.JsonPrimitive(from))
            put("type", kotlinx.serialization.json.JsonPrimitive(type))
            put("timestamp", kotlinx.serialization.json.JsonPrimitive(timestamp))
            put("payload", kotlinx.serialization.json.JsonPrimitive(payload))
        }.toString().toByteArray()

    private suspend fun postToPeer(peer: PeerConnection, type: String, timestamp: Long, payload: String): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val base = if ("://" in peer.endpoint) peer.endpoint else "http://${peer.endpoint}"
            val body = encodeMessage(localNodeId, type, timestamp, payload)
            val request = okhttp3.Request.Builder().url("${base.trimEnd('/')}/sync")
                .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        syncStats.messagesSent.incrementAndGet()
                        syncStats.bytesSent.addAndGet(body.size.toLong())
                        true
                    } else {
                        peer.status = ConnectionStatus.ERROR
                        false
                    }
                }
            } catch (e: java.io.IOException) {
                peer.status = ConnectionStatus.ERROR
                false
            }
        }
}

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
 * Sync configuration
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
 * Peer connection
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
