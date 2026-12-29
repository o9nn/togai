package org.ninelym.layla.cognition

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.CognitiveEngineSnapshot
import org.ninecog.cognitive.api.CognitiveMeshAPI
import org.ninecog.cognitive.ecan.AttentionAllocationResult
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.LinkType
import org.ninecog.cognitive.metacognition.IntrospectionResult
import org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.memory.MemoryEntry
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The app's one [CognitiveEngine] (module `:cognitive`), fed by real app activity and persisted.
 *
 * - **Persistence**: [restore] loads the engine from [stateFile] (written by [save] with
 *   [CognitiveEngine.snapshotState]); saving writes a temporary file and renames it, so a crash while
 *   saving never leaves a half-written state. Links whose atoms are gone are dropped when saving,
 *   because a snapshot with such links can't be restored.
 * - **Input**: [syncConversations] and [syncMemories] turn the chat history and the saved memories
 *   into atoms and links (see [ChatCognitionMapping]); [start] keeps them in step with the live
 *   chat and memory flows. Deleted messages and memories are removed from the engine as well.
 * - **Attention**: [start] runs the ECAN attention cycle every [attentionIntervalMs] and saves the
 *   state every [saveIntervalMs] when it changed.
 * - **Time crystal**: the engine's time crystal neuron (`Neuron [3,4,3,3]`, deep tree echo agent)
 *   paces attention: with [timeCrystalModulation] (on by default) each cycle scales attention
 *   spreading by `0.5 + universal rhythm` ([CognitiveEngine.currentAttentionGain]). [timeCrystal]
 *   reads its state, advanced to now.
 * - **Mesh API**: [startMesh] serves the engine over HTTP/WebSocket ([CognitiveMeshAPI]).
 *
 * The engine is not thread-safe, so every access from the app goes through [withEngine], which runs
 * one block at a time. The Mesh API server, once started, reads the engine from its own threads.
 */
class CognitionService(
    /** Where the engine state is stored (the app's filesDir/cognition/engine.json). */
    val stateFile: File,
    private val engine: CognitiveEngine = CognitiveEngine(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** How often the ECAN attention cycle runs once [start]ed. */
    private val attentionIntervalMs: Long = DEFAULT_ATTENTION_INTERVAL_MS,
    /** How often a changed state is saved once [start]ed. */
    private val saveIntervalMs: Long = DEFAULT_SAVE_INTERVAL_MS,
    /** Whether the engine's attention spreading follows its time crystal rhythm. */
    timeCrystalModulation: Boolean = true
) {
    init {
        engine.timeCrystalModulation = timeCrystalModulation
    }

    private val lock = Mutex()
    private val mapping = ChatCognitionMapping()
    private val json = Json { allowSpecialFloatingPointValues = true; ignoreUnknownKeys = true }

    @Volatile private var dirty = false
    private var jobs: List<Job> = emptyList()
    private var mesh: CognitiveMeshAPI? = null

    private val _status = MutableStateFlow(CognitionStatus())

    /** Persistence, attention-cycle and Mesh API status, updated as they change. */
    val status: StateFlow<CognitionStatus> = _status.asStateFlow()

    /**
     * Run [block] with exclusive access to the engine, on a background thread. Use this for any
     * engine call not covered by this class.
     */
    suspend fun <T> withEngine(block: (CognitiveEngine) -> T): T = lock.withLock {
        withContext(Dispatchers.Default) { block(engine) }
    }

    // ---- persistence ----

    /**
     * Restore the engine from [stateFile]. Returns true when a saved state was loaded, false when
     * there is none yet (first run). A corrupt or incompatible file fails (the engine is left
     * empty) and is recorded in [status]; it is kept so it can be inspected, and is overwritten by
     * the next [save].
     */
    suspend fun restore(): Result<Boolean> = runCatching {
        withEngine { engine ->
            if (!stateFile.isFile) return@withEngine false
            engine.restoreState(stateFile)
            mapping.reset(engine.findAtoms { true }.map { it.id })
            true
        }
    }.also { result ->
        _status.value = _status.value.copy(
            restoredAt = if (result.getOrNull() == true) clock() else _status.value.restoredAt,
            persistenceError = result.exceptionOrNull()?.let { "Saved engine state could not be restored: ${it.message ?: it}" }
        )
    }

    /**
     * Write the engine state to [stateFile] (atomically: temporary file, then rename). Links whose
     * atoms no longer exist are left out, so the file always restores.
     */
    suspend fun save(): Result<Unit> = runCatching {
        withEngine { engine ->
            val snapshot = pruned(engine.snapshotState())
            stateFile.parentFile?.mkdirs()
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            tmp.writeText(json.encodeToString(CognitiveEngineSnapshot.serializer(), snapshot))
            if (!tmp.renameTo(stateFile)) {
                stateFile.delete()
                check(tmp.renameTo(stateFile)) { "Could not replace $stateFile" }
            }
            dirty = false
        }
    }.also { result ->
        _status.value = _status.value.copy(
            savedAt = if (result.isSuccess) clock() else _status.value.savedAt,
            persistenceError = result.exceptionOrNull()?.let { "Engine state could not be saved: ${it.message ?: it}" }
        )
    }

    /** Save only when something changed since the last save. */
    suspend fun saveIfChanged(): Result<Unit> = if (dirty) save() else Result.success(Unit)

    private fun pruned(snapshot: CognitiveEngineSnapshot): CognitiveEngineSnapshot {
        val ids = snapshot.hypergraph.atoms.map { it.id }.toSet()
        val links = snapshot.hypergraph.links.filter { link -> link.targets.all { it in ids } }
        return if (links.size == snapshot.hypergraph.links.size) snapshot
        else snapshot.copy(hypergraph = snapshot.hypergraph.copy(links = links))
    }

    // ---- input from the app ----

    /**
     * Bring the engine in line with [conversations]: new finished messages become atoms (with their
     * conversation, the concepts they mention and, for a reply, the message it answers); atoms of
     * deleted messages and conversations are removed.
     */
    suspend fun syncConversations(conversations: Collection<Conversation>): IngestReport =
        ingest { engine -> mapping.syncConversations(engine, conversations) }

    /** Bring the engine in line with the saved [memories] (added, edited and deleted ones). */
    suspend fun syncMemories(memories: List<MemoryEntry>): IngestReport =
        ingest { engine -> mapping.syncMemories(engine, memories) }

    private suspend fun ingest(block: (CognitiveEngine) -> IngestReport): IngestReport = withEngine { engine ->
        val report = block(engine)
        if (report.removedAtoms > 0) {
            // Removing an atom leaves its links behind: drop them, and the concepts that only the
            // removed messages/memories mentioned, so nothing of deleted text stays in the engine
            val snapshot = pruned(engine.snapshotState())
            val linked = snapshot.hypergraph.links.flatMap { it.targets }.toSet()
            val orphans = snapshot.hypergraph.atoms.filter { ChatCognitionMapping.isConcept(it.id) && it.id !in linked }
            val cleaned = if (orphans.isEmpty()) snapshot else snapshot.copy(
                hypergraph = snapshot.hypergraph.copy(atoms = snapshot.hypergraph.atoms - orphans.toSet()),
                fragments = snapshot.fragments.filter { f -> orphans.none { it.id == f.id } }
            )
            engine.restoreState(cleaned)
            mapping.reset(cleaned.hypergraph.atoms.map { it.id })
        }
        if (report.changed) dirty = true
        report
    }.also { report -> if (report.changed) _status.value = _status.value.copy(lastIngestAt = clock()) }

    /**
     * Run one ECAN attention allocation cycle now.
     */
    suspend fun runAttentionCycle(): AttentionAllocationResult {
        val (result, gain) = withEngine { it.runAttentionCycle() to it.currentAttentionGain() }
        dirty = true
        _status.value = _status.value.copy(
            lastCycleAt = clock(),
            cyclesRun = _status.value.cyclesRun + 1,
            lastCycleFocus = result.focusAtoms.size,
            lastCycleGain = gain.toFloat()
        )
        return result
    }

    /**
     * The engine's time crystal neuron, advanced to now: context and structure, cycle length,
     * per-scale phase/amplitude/order parameter, universal rhythm, active components and the
     * attention gain it sets.
     */
    suspend fun timeCrystal(): TimeCrystalSnapshot = withEngine { it.timeCrystalSnapshot() }

    /**
     * Keep the engine fed and maintained in [scope] (the application scope): follow [conversations]
     * and [memories], run the attention cycle and save periodically. Call [restore] first, and pass
     * [conversations] only once the saved chats are loaded (an empty map means "no conversations"
     * and removes their atoms); null skips that input. Calling it again replaces the previous loops.
     */
    fun start(
        scope: CoroutineScope,
        conversations: Flow<Map<String, Conversation>>?,
        memories: Flow<List<MemoryEntry>>?
    ) {
        stop()
        val reportError: (Throwable) -> Unit = { e ->
            _status.value = _status.value.copy(ingestError = e.message ?: e.toString())
        }
        jobs = listOfNotNull(
            conversations?.conflate()
                ?.onEach { runCatching { syncConversations(it.values) }.onFailure(reportError) }
                ?.catch { reportError(it) }
                ?.launchIn(scope),
            memories?.conflate()
                ?.onEach { runCatching { syncMemories(it) }.onFailure(reportError) }
                ?.catch { reportError(it) }
                ?.launchIn(scope),
            scope.launch {
                while (isActive) {
                    delay(attentionIntervalMs)
                    runCatching { runAttentionCycle() }.onFailure(reportError)
                }
            },
            scope.launch {
                while (isActive) {
                    delay(saveIntervalMs)
                    saveIfChanged()
                }
            }
        )
        _status.value = _status.value.copy(running = true)
    }

    /** Stop the loops started by [start] (the engine and the Mesh API stay as they are). */
    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        _status.value = _status.value.copy(running = false)
    }

    // ---- reading ----

    /** Measured statistics of the engine right now. */
    suspend fun statistics(topCount: Int = 10): EngineStatistics = withEngine { engine ->
        val stats = engine.getStatistics()
        val atoms = engine.findAtoms { true }
        EngineStatistics(
            atoms = stats.totalAtoms,
            links = stats.totalLinks,
            averageSti = stats.averageAttention,
            // The engine reports a 0..1 fraction; this API (and the engine screen) uses 0..100.
            healthPercentage = stats.systemHealthPercentage * 100f,
            typeDistribution = stats.typeDistribution.filterValues { it > 0 },
            stiHistogram = STI_BUCKETS.map { bucket -> bucket to atoms.count { it.attentionValue.sti in bucket.range } },
            topAtoms = atoms.sortedByDescending { it.attentionValue.sti }.take(topCount).map(::view)
        )
    }

    /**
     * Atoms whose name or id contains [query] (case-insensitive), highest STI first; all atoms
     * (highest STI first) when [query] is blank.
     */
    suspend fun searchAtoms(query: String, limit: Int = 50): List<AtomView> = withEngine { engine ->
        val q = query.trim()
        engine.findAtoms { q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true) }
            .sortedByDescending { it.attentionValue.sti }
            .take(limit)
            .map(::view)
    }

    /** The links that include atom [atomId], each with the other atoms it connects. */
    suspend fun linksOf(atomId: String): List<LinkView> = withEngine { engine ->
        val snapshot = engine.snapshotState().hypergraph
        val atoms = snapshot.atoms.associateBy { it.id }
        snapshot.links.filter { atomId in it.targets }.map { link ->
            LinkView(
                id = link.id,
                type = link.type,
                label = link.id.substringBefore(':'),
                outgoing = link.targets.firstOrNull() == atomId,
                others = link.targets.filter { it != atomId }.mapNotNull { id -> atoms[id]?.toAtom()?.let(::view) }
            )
        }
    }

    /** Run the engine's meta-cognitive introspection over the current graph. */
    suspend fun introspect(): IntrospectionResult = withEngine { it.performMetaCognitiveIntrospection() }

    /** Measure the Phase 6 tensor signature now. */
    suspend fun phase6Signature(): Phase6Values = withEngine { engine ->
        val t = engine.getPhase6TensorSignature()
        Phase6Values(functions = t.modality, tests = t.depth, docs = t.context, synthesis = t.salience, autonomy = t.autonomyIndex)
    }

    // ---- Cognitive Mesh API ----

    /**
     * Start the Cognitive Mesh API server on [port] (0 picks a free port). It binds to the loopback
     * interface unless [lan] is true, in which case every interface is bound and other devices on
     * the network can connect; the server has NO authentication, so anyone who can reach it can read
     * and add to the engine. Returns the URL(s) it can be reached at.
     */
    suspend fun startMesh(port: Int = DEFAULT_MESH_PORT, lan: Boolean = false): Result<List<String>> = runCatching {
        check(mesh == null) { "The Cognitive Mesh API is already running" }
        val host = if (lan) "0.0.0.0" else "127.0.0.1"
        val api = CognitiveMeshAPI(engine, port = port, host = host)
        val bound = api.start()
        mesh = api
        val hosts = if (lan) lanAddresses().ifEmpty { listOf("127.0.0.1") } else listOf("127.0.0.1")
        hosts.map { "http://$it:$bound" }
    }.also { result ->
        _status.value = _status.value.copy(
            meshUrls = result.getOrNull() ?: _status.value.meshUrls,
            meshLan = if (result.isSuccess) lan else _status.value.meshLan,
            meshError = result.exceptionOrNull()?.let { "Mesh API could not start: ${it.message ?: it}" }
        )
    }

    /** Stop the Mesh API server; does nothing when it isn't running. */
    fun stopMesh() {
        mesh?.stop()
        mesh = null
        _status.value = _status.value.copy(meshUrls = emptyList(), meshLan = false, meshError = null)
    }

    /** Stop the loops and the Mesh API, then save. */
    suspend fun shutdown() {
        stop()
        stopMesh()
        saveIfChanged()
    }

    private fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun view(atom: Atom) = AtomView(
        id = atom.id,
        type = atom.type,
        name = atom.name,
        sti = atom.attentionValue.sti,
        lti = atom.attentionValue.lti,
        strength = atom.truthValue.strength,
        confidence = atom.truthValue.confidence
    )

    /** Defaults. */
    companion object {
        /** Default attention-cycle interval: one minute. */
        const val DEFAULT_ATTENTION_INTERVAL_MS = 60_000L
        /** Default save interval: five minutes. */
        const val DEFAULT_SAVE_INTERVAL_MS = 300_000L
        /** Default Mesh API port. */
        const val DEFAULT_MESH_PORT = 8080

        /** The STI ranges of [EngineStatistics.stiHistogram]. */
        val STI_BUCKETS: List<StiBucket> = listOf(
            StiBucket("< 0.1", Float.NEGATIVE_INFINITY..0.0999999f),
            StiBucket("0.1–0.3", 0.1f..0.2999999f),
            StiBucket("0.3–0.5", 0.3f..0.4999999f),
            StiBucket("0.5–0.7", 0.5f..0.6999999f),
            StiBucket("0.7–1.0", 0.7f..1.0f),
            StiBucket("> 1.0", 1.0000001f..Float.POSITIVE_INFINITY)
        )
    }
}

/** What happened to the engine in the background, for the Engine and Status screens. */
data class CognitionStatus(
    /** Whether the feed/attention/save loops are running. */
    val running: Boolean = false,
    /** When a saved state was restored, epoch ms. */
    val restoredAt: Long? = null,
    /** When the state was last saved, epoch ms. */
    val savedAt: Long? = null,
    /** Why restoring or saving failed, if it did. */
    val persistenceError: String? = null,
    /** When chat or memory activity last changed the engine. */
    val lastIngestAt: Long? = null,
    /** Why feeding the engine failed, if it did. */
    val ingestError: String? = null,
    /** Attention cycles run in this process. */
    val cyclesRun: Int = 0,
    /** When the last attention cycle ran. */
    val lastCycleAt: Long? = null,
    /** Atoms in the attentional focus after the last cycle. */
    val lastCycleFocus: Int = 0,
    /** Attention spreading gain the time crystal rhythm set for the last cycle (1 without modulation). */
    val lastCycleGain: Float = 1f,
    /** URLs of the running Mesh API server; empty when it is stopped. */
    val meshUrls: List<String> = emptyList(),
    /** Whether the running Mesh API server accepts connections from the network. */
    val meshLan: Boolean = false,
    /** Why the Mesh API could not start, if it couldn't. */
    val meshError: String? = null
)

/** What one [CognitionService.syncConversations] / [CognitionService.syncMemories] call changed. */
data class IngestReport(
    /** Atoms added. */
    val addedAtoms: Int = 0,
    /** Links added. */
    val addedLinks: Int = 0,
    /** Existing atoms whose attention was raised because they were mentioned again. */
    val stimulatedAtoms: Int = 0,
    /** Atoms removed because their message, conversation or memory is gone. */
    val removedAtoms: Int = 0
) {
    /** Whether the engine changed. */
    val changed: Boolean get() = addedAtoms + addedLinks + stimulatedAtoms + removedAtoms > 0

    /** Sum of two reports. */
    operator fun plus(other: IngestReport) = IngestReport(
        addedAtoms + other.addedAtoms, addedLinks + other.addedLinks,
        stimulatedAtoms + other.stimulatedAtoms, removedAtoms + other.removedAtoms
    )
}

/** One atom as shown in the app. */
data class AtomView(
    /** Atom id. */
    val id: String,
    /** Atom type. */
    val type: AtomType,
    /** Atom name. */
    val name: String,
    /** Short-term importance. */
    val sti: Float,
    /** Long-term importance. */
    val lti: Float,
    /** Truth strength. */
    val strength: Float,
    /** Truth confidence. */
    val confidence: Float
)

/** A link of an atom, seen from that atom. */
data class LinkView(
    /** Link id (`label:source:target`). */
    val id: String,
    /** Link type. */
    val type: LinkType,
    /** The relation label (the id's first part, e.g. `mentions`). */
    val label: String,
    /** True when the atom is the link's source (first target). */
    val outgoing: Boolean,
    /** The other atoms of the link. */
    val others: List<AtomView>
)

/** A named STI range. */
data class StiBucket(
    /** Label shown in the histogram. */
    val label: String,
    /** The STI values in this bucket. */
    val range: ClosedFloatingPointRange<Float>
)

/** Measured engine statistics. */
data class EngineStatistics(
    /** Atom count. */
    val atoms: Int,
    /** Link count. */
    val links: Int,
    /** Mean STI. */
    val averageSti: Float,
    /** Health from the engine's verification, 0..100. */
    val healthPercentage: Float,
    /** Atom count per type (types with atoms only). */
    val typeDistribution: Map<AtomType, Int>,
    /** Atom count per STI bucket ([CognitionService.STI_BUCKETS]). */
    val stiHistogram: List<Pair<StiBucket, Int>>,
    /** The atoms with the highest STI. */
    val topAtoms: List<AtomView>
)

/** The Phase 6 tensor signature as measured by the engine. */
data class Phase6Values(
    /** Share of core cognitive functions that have run. */
    val functions: Float,
    /** Share of active tensors passing validation. */
    val tests: Float,
    /** KDoc coverage of the engine's public API (measured at build time). */
    val docs: Float,
    /** Unification index of the latest unified state. */
    val synthesis: Float,
    /** Validation health. */
    val autonomy: Float
)
