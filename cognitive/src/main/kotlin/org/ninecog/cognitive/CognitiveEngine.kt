package org.ninecog.cognitive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import org.ninecog.cognitive.hypergraph.Hypergraph
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.TruthValue
import org.ninecog.cognitive.hypergraph.AttentionValue
import org.ninecog.cognitive.hypergraph.HyperLink
import org.ninecog.cognitive.hypergraph.LinkType
import org.ninecog.cognitive.scheme.SchemeCognitiveGrammar
import org.ninecog.cognitive.tensor.TensorFragmentProcessor
import org.ninecog.cognitive.verification.CognitiveVerificationSystem
import org.ninecog.cognitive.visualization.CognitiveVisualizer
import org.ninecog.cognitive.ecan.ECANKernel
import org.ninecog.cognitive.ecan.ECANScheduler
import org.ninecog.cognitive.ecan.ECANTask
import org.ninecog.cognitive.metacognition.MetaCognitivePathwaySystem
import org.ninecog.cognitive.metacognition.EvolutionaryOptimizer
import org.ninecog.cognitive.metacognition.RecursiveVerificationSystem
import org.ninecog.cognitive.unification.*
import org.ninecog.cognitive.hypergraph.HypergraphPersistence
import org.ninecog.cognitive.tensor.TensorFragment
import org.ninecog.cognitive.timecrystal.TimeCrystalNeuron
import org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Minimum total importance for an atom to appear in CognitiveState.tensors. */
private const val ACTIVE_TENSOR_THRESHOLD = 0.1f

/**
 * Main cognitive engine integrating Phase 1, 2, 5, and 6 components
 * 
 * Provides unified interface for cognitive primitives, foundational
 * hypergraph encoding, ECAN attention allocation system, recursive
 * meta-cognition with evolutionary optimization, and comprehensive
 * testing with cognitive unification.
 *
 * **Time crystal rhythm.** The engine owns a [TimeCrystalNeuron] ([timeCrystal], by default
 * `Neuron [3,4,3,3]` for the deep tree echo agent). Each attention cycle first advances it by the
 * time elapsed since it was last advanced (wall time from [nanoClock], at most
 * [MAX_CRYSTAL_ADVANCE_SECONDS] per step so a long pause cannot stall a cycle), or by an explicit
 * interval ([runAttentionCycle] with `elapsedSeconds`). When [timeCrystalModulation] is on, the
 * cycle's attention spreading is scaled by [attentionGain] of the neuron's universal rhythm:
 * `0.5 + rhythm`, i.e. 1.5× at the peak of the slow (0.5 s / 1 s) oscillators and 0.5× at their
 * trough, so activation spreads in waves paced by the slow rhythm. Modulation is off by default
 * (the plain ECAN amounts, deterministic for tests); the app turns it on.
 */
class CognitiveEngine(
    private val hypergraph: Hypergraph = Hypergraph(),
    /** The time crystal neuron that paces attention (see the class description). */
    val timeCrystal: TimeCrystalNeuron = TimeCrystalNeuron.default(),
    timeCrystalModulation: Boolean = false,
    /** Monotonic clock in nanoseconds that advances [timeCrystal] in [runAttentionCycle]. */
    private val nanoClock: () -> Long = System::nanoTime
) {

    /** Whether attention spreading is scaled by the time crystal rhythm ([attentionGain]). */
    @Volatile
    var timeCrystalModulation: Boolean = timeCrystalModulation

    private val crystalLock = Any()
    private var lastCrystalAdvanceNanos: Long = nanoClock()
    
    private val schemeGrammar = SchemeCognitiveGrammar()
    private val engineJson = Json { allowSpecialFloatingPointValues = true }
    private val tensorProcessor = TensorFragmentProcessor()
    private val verificationSystem = CognitiveVerificationSystem()
    private val visualizer = CognitiveVisualizer()
    
    // Phase 2: ECAN components
    private val ecanKernel = ECANKernel(hypergraph)
    private val ecanScheduler = ECANScheduler(ecanKernel)
    
    // Phase 5: Meta-cognition and recursive optimization components
    private val metaCognitiveSystem = MetaCognitivePathwaySystem(hypergraph, ecanKernel)
    private val evolutionaryOptimizer = EvolutionaryOptimizer(hypergraph, ecanKernel, metaCognitiveSystem)
    private val recursiveVerificationSystem = RecursiveVerificationSystem(
        hypergraph, ecanKernel, verificationSystem, metaCognitiveSystem, evolutionaryOptimizer
    )
    
    // Phase 6: Cognitive Unification components
    private val stateMonitor = UnifiedCognitiveStateMonitor(
        hypergraph, ecanKernel, metaCognitiveSystem, evolutionaryOptimizer, recursiveVerificationSystem
    )
    private val consistencyVerifier = CognitiveConsistencyVerifier(
        hypergraph, ecanKernel, metaCognitiveSystem, evolutionaryOptimizer, recursiveVerificationSystem, stateMonitor
    )
    
    /**
     * Process Scheme expression and add to hypergraph
     */
    fun processSchemeExpression(expression: String): ProcessingResult {
        return try {
            val program = schemeGrammar.parseProgram(expression)
            val atoms = program.atoms
            val addedAtoms = mutableListOf<Atom>()
            
            atoms.forEach { atom ->
                if (hypergraph.addAtom(atom)) {
                    addedAtoms.add(atom)
                    // Store a tensor fragment for each new atom
                    tensorProcessor.putFragment(tensorProcessor.atomToFragment(atom))
                }
            }
            var addedLinks = 0
            program.links.forEach { link ->
                if (hypergraph.getLink(link.id) == null && hypergraph.addLink(link)) addedLinks++
            }
            
            ProcessingResult.success(
                message = "Processed ${addedAtoms.size} atoms and $addedLinks links from expression",
                atoms = addedAtoms
            )
        } catch (e: Exception) {
            ProcessingResult.failure("Failed to process expression: ${e.message}")
        }
    }

    /**
     * Construct an Atom from individual fields and add it to the hypergraph
     */
    fun addAtom(
        id: String,
        type: AtomType,
        name: String,
        truthStrength: Float,
        truthConfidence: Float,
        attentionSTI: Float,
        attentionLTI: Float
    ): ProcessingResult {
        val atom = Atom(
            id = id,
            type = type,
            name = name,
            truthValue = TruthValue(strength = truthStrength, confidence = truthConfidence),
            attentionValue = AttentionValue(sti = attentionSTI, lti = attentionLTI)
        )
        return try {
            if (hypergraph.addAtom(atom)) {
                ProcessingResult.success(
                    message = "Added atom ${atom.id}",
                    atoms = listOf(atom)
                )
            } else {
                ProcessingResult.failure("Atom with id ${atom.id} already exists")
            }
        } catch (e: Exception) {
            ProcessingResult.failure("Failed to add atom ${atom.id}: ${e.message}")
        }
    }

    /**
     * Link two existing atoms with a named relation. The label is kept in the
     * link id; EVALUATION is the default type because an EvaluationLink is a
     * predicate-labelled relation between atoms.
     */
    fun addLink(
        sourceId: String,
        targetId: String,
        label: String,
        type: LinkType = LinkType.EVALUATION
    ): ProcessingResult {
        val link = HyperLink(
            id = "$label:$sourceId:$targetId",
            type = type,
            targets = listOf(sourceId, targetId)
        )
        return if (hypergraph.addLink(link)) {
            ProcessingResult.success(message = "Linked $sourceId -[$label]-> $targetId")
        } else {
            ProcessingResult.failure("Cannot link $sourceId -> $targetId: both atoms must exist")
        }
    }

    /**
     * Runs one ECAN attention allocation cycle (rent collection, fund distribution and attention
     * spreading) via the engine's [ECANKernel], after advancing [timeCrystal] to now
     * ([advanceTimeCrystal]); spreading is scaled by [currentAttentionGain].
     */
    fun runAttentionCycle(): org.ninecog.cognitive.ecan.AttentionAllocationResult {
        advanceTimeCrystal()
        return ecanKernel.runAttentionCycle(currentAttentionGain().toFloat())
    }

    /**
     * Like [runAttentionCycle], but advances [timeCrystal] by exactly [elapsedSeconds] instead of
     * the wall time (which is then counted from now), for reproducible runs.
     */
    fun runAttentionCycle(elapsedSeconds: Double): org.ninecog.cognitive.ecan.AttentionAllocationResult {
        synchronized(crystalLock) {
            timeCrystal.advance(elapsedSeconds)
            lastCrystalAdvanceNanos = nanoClock()
        }
        return ecanKernel.runAttentionCycle(currentAttentionGain().toFloat())
    }

    /**
     * Advance [timeCrystal] by the wall time since it was last advanced (at most
     * [MAX_CRYSTAL_ADVANCE_SECONDS]); returns the seconds it advanced.
     */
    fun advanceTimeCrystal(): Double = synchronized(crystalLock) {
        val now = nanoClock()
        val elapsed = ((now - lastCrystalAdvanceNanos) / 1e9).coerceIn(0.0, MAX_CRYSTAL_ADVANCE_SECONDS)
        lastCrystalAdvanceNanos = now
        timeCrystal.advance(elapsed)
        elapsed
    }

    /** Gain the next attention cycle applies to spreading: [attentionGain] of the rhythm when modulating, else 1. */
    fun currentAttentionGain(): Double =
        if (timeCrystalModulation) attentionGain(timeCrystal.universalRhythm()) else 1.0

    /**
     * Model summary and current state of [timeCrystal], with the engine's modulation setting and
     * current gain; advanced to now first unless [advanceToNow] is false.
     */
    fun timeCrystalSnapshot(advanceToNow: Boolean = true): TimeCrystalSnapshot {
        if (advanceToNow) advanceTimeCrystal()
        return timeCrystal.snapshot().copy(
            attentionModulation = timeCrystalModulation,
            attentionGain = currentAttentionGain()
        )
    }

    // ---- Self-healing operations ----
    // CognitiveState.tensors are derived from atoms (salience = STI, autonomyIndex = LTI,
    // context = truth confidence); there is no separate tensor store, so these act on atoms.

    /** Rescale active atoms' STI so its mean/std match the target. Returns atoms updated. */
    fun normalizeAttention(targetMean: Float, targetStdDev: Float): Int {
        val active = hypergraph.getActiveAtoms(ACTIVE_TENSOR_THRESHOLD)
        if (active.isEmpty()) return 0
        val stis = active.map { it.attentionValue.sti }
        val mean = stis.average().toFloat()
        val std = Math.sqrt(stis.map { (it - mean) * (it - mean) }.average()).toFloat()
        active.forEach { atom ->
            val z = if (std > 0f) (atom.attentionValue.sti - mean) / std else 0f
            val sti = (targetMean + z * targetStdDev).coerceAtLeast(0f)
            hypergraph.updateAtomAttention(atom.id, atom.attentionValue.copy(sti = sti))
        }
        return active.size
    }

    /** Move each active atom's STI toward the current mean by [factor] (0..1). Returns atoms updated. */
    fun applyAttentionSmoothing(factor: Float): Int {
        val active = hypergraph.getActiveAtoms(ACTIVE_TENSOR_THRESHOLD)
        if (active.isEmpty()) return 0
        val f = factor.coerceIn(0f, 1f)
        val mean = active.map { it.attentionValue.sti }.average().toFloat()
        active.forEach { atom ->
            val sti = atom.attentionValue.sti + f * (mean - atom.attentionValue.sti)
            hypergraph.updateAtomAttention(atom.id, atom.attentionValue.copy(sti = sti))
        }
        return active.size
    }

    /** Scale STI by (1 - rate) for active atoms whose STI exceeds [threshold]. Returns atoms decayed. */
    fun decayHighAttention(rate: Float, threshold: Float): Int {
        val r = rate.coerceIn(0f, 1f)
        val high = hypergraph.getActiveAtoms(ACTIVE_TENSOR_THRESHOLD).filter { it.attentionValue.sti > threshold }
        high.forEach { atom ->
            hypergraph.updateAtomAttention(atom.id, atom.attentionValue.copy(sti = atom.attentionValue.sti * (1 - r)))
        }
        return high.size
    }

    /**
     * Reset the non-finite truth/attention values of the atom behind active tensor [index]
     * (same order as CognitiveState.tensors). Re-checks first, since the list can change between
     * detection and recovery. Returns true if the atom was repaired.
     */
    fun resetTensor(index: Int): Boolean {
        val atom = hypergraph.getActiveAtoms(ACTIVE_TENSOR_THRESHOLD).getOrNull(index) ?: return false
        val tv = atom.truthValue
        val av = atom.attentionValue
        val badTruth = !tv.strength.isFinite() || !tv.confidence.isFinite()
        val badAttention = !av.sti.isFinite() || !av.lti.isFinite()
        if (!badTruth && !badAttention) return false
        return hypergraph.updateAtom(atom.copy(
            truthValue = if (badTruth) TruthValue.DEFAULT else tv,
            attentionValue = if (badAttention) AttentionValue.DEFAULT else av
        ))
    }

    /**
     * Clamp every atom to the TruthValue/AttentionValue validity rules: truth strength and
     * confidence in [0, 1], STI/LTI >= 0. Returns atoms changed.
     */
    fun clampAllTensors(): Int {
        var changed = 0
        hypergraph.getAllAtoms().forEach { atom ->
            val tv = atom.truthValue
            val av = atom.attentionValue
            val clampedTv = TruthValue(tv.strength.coerceIn(0f, 1f), tv.confidence.coerceIn(0f, 1f))
            val clampedAv = AttentionValue(av.sti.coerceAtLeast(0f), av.lti.coerceAtLeast(0f))
            if (clampedTv != tv || clampedAv != av) {
                hypergraph.updateAtom(atom.copy(truthValue = clampedTv, attentionValue = clampedAv))
                changed++
            }
        }
        return changed
    }

    /** Clear the completed-task history held by this engine's scheduler. */
    fun clearCaches() {
        ecanScheduler.clearCompletedTasks()
    }

    /**
     * Atoms for which [predicate] returns true
     */
    fun findAtoms(predicate: (Atom) -> Boolean): List<Atom> = hypergraph.getAllAtoms().filter(predicate)
    
    /**
     * Renders atoms as a Scheme-style expression: all atoms of [atomType] when given, otherwise
     * the atoms whose attention is active (total importance >= 0.3, the same set
     * Hypergraph.getActiveTensors(0.3f) builds its tensors from), one entry per active tensor.
     */
    fun generateSchemeExpression(atomType: AtomType? = null): String {
        val atoms = if (atomType != null) {
            hypergraph.getAtomsByType(atomType)
        } else {
            hypergraph.getActiveAtoms(0.3f)
        }
        
        return schemeGrammar.atomsToExpression(atoms)
    }
    
    /**
     * Get current cognitive state as tensor collection
     */
    fun getCognitiveState(): CognitiveState {
        val activeTensors = hypergraph.getActiveTensors(ACTIVE_TENSOR_THRESHOLD)
        val activeFragments = tensorProcessor.getActiveFragments(0.1f)
        val verificationReport = verificationSystem.runSystemVerification(
            hypergraph, 
            activeFragments
        )
        
        return CognitiveState(
            tensors = activeTensors,
            atomCount = hypergraph.getStats().atomCount,
            fragmentCount = activeFragments.size,
            systemHealth = verificationReport.overallHealth,
            averageAttention = hypergraph.getStats().averageAttention
        )
    }
    
    /**
     * Create cognitive visualization
     */
    fun visualize(format: VisualizationFormat = VisualizationFormat.SUMMARY): String {
        return when (format) {
            VisualizationFormat.SUMMARY -> {
                val tensors = hypergraph.getActiveTensors(0.0f)
                visualizer.generateSummaryReport(hypergraph, tensors)
            }
            VisualizationFormat.HYPERGRAPH -> visualizer.visualizeHypergraph(hypergraph)
            VisualizationFormat.DOT_GRAPH -> visualizer.generateDotGraph(hypergraph)
            VisualizationFormat.CSV_EXPORT -> {
                val tensors = hypergraph.getActiveTensors(0.0f)
                visualizer.exportTensorData(tensors)
            }
        }
    }
    
    /**
     * Run system verification and return report
     */
    fun verify(): org.ninecog.cognitive.verification.SystemVerificationReport {
        val activeFragments = tensorProcessor.getActiveFragments(0.0f)
        return verificationSystem.runSystemVerification(hypergraph, activeFragments)
    }
    
    /**
     * Cleanup old fragments and optimize memory usage
     */
    fun optimize() {
        tensorProcessor.cleanup(maxAge = 3600000, minAttention = 0.05f)
    }
    
    // ===============================
    // Phase 2: ECAN Methods
    // ===============================
    
    /**
     * Perform ECAN attention allocation cycle
     */
    fun performAttentionAllocation(): org.ninecog.cognitive.ecan.AttentionAllocationResult {
        return ecanKernel.allocateAttention()
    }
    
    /**
     * Schedule an ECAN task for execution
     */
    fun scheduleECANTask(
        name: String,
        tasks: Float,
        attention: Float, 
        priority: Float,
        resources: Float,
        executor: org.ninecog.cognitive.ecan.TaskExecutor,
        deadline: Long? = null
    ): String {
        val ecanTask = org.ninecog.cognitive.ecan.ECANTask(tasks, attention, priority, resources)
        return ecanScheduler.scheduleTask(name, ecanTask, executor, deadline)
    }
    
    /**
     * Process scheduled ECAN tasks
     */
    fun processECANTasks(): org.ninecog.cognitive.ecan.SchedulingResult {
        return ecanScheduler.processTasks()
    }
    
    /**
     * Convert cognitive tensor to ECAN task representation
     */
    fun tensorToECANTask(tensor: CognitiveTensor): org.ninecog.cognitive.ecan.ECANTask {
        return ecanKernel.tensorToECANTask(tensor)
    }
    
    /**
     * Convert ECAN task to cognitive tensor
     */
    fun ecanTaskToTensor(task: org.ninecog.cognitive.ecan.ECANTask, context: Float = 0.5f): CognitiveTensor {
        return ecanKernel.ecanTaskToTensor(task, context)
    }
    
    /**
     * Perform activation spreading across the cognitive mesh
     */
    fun performActivationSpreading(
        initialAtomIds: List<String>,
        spreadingStrength: Float = 0.8f,
        maxDepth: Int = 3
    ): org.ninecog.cognitive.hypergraph.ActivationSpreadingResult {
        return hypergraph.performActivationSpreading(initialAtomIds, spreadingStrength, maxDepth)
    }
    
    /**
     * Get mesh connectivity analysis
     */
    fun getMeshConnectivity(minAttention: Float = 0.3f): org.ninecog.cognitive.hypergraph.MeshConnectivityResult {
        return hypergraph.getMeshConnectivity(minAttention)
    }
    
    /**
     * Run ECAN-specific verification
     */
    fun verifyECAN(): org.ninecog.cognitive.verification.ECANVerificationReport {
        return verificationSystem.verifyECANSystem(hypergraph, ecanKernel)
    }
    
    /**
     * Get ECAN system statistics
     */
    fun getECANStats(): org.ninecog.cognitive.ecan.ECANStats {
        return ecanKernel.getECANStats()
    }
    
    /**
     * Get ECAN scheduler statistics
     */
    fun getECANSchedulerStats(): org.ninecog.cognitive.ecan.SchedulerStats {
        return ecanScheduler.getSchedulerStats()
    }
    
    /**
     * Add a cognitive primitive directly
     */
    fun addCognitivePrimitive(
        name: String,
        type: AtomType,
        tensor: CognitiveTensor
    ): Boolean {
        val atom = Atom(
            id = "primitive-${System.currentTimeMillis()}-${(Math.random() * 1000).toInt()}",
            type = type,
            name = name
        )
        
        val success = hypergraph.addAtom(atom)
        if (success) {
            tensorProcessor.createFragment(atom.id, tensor)
        }
        
        return success
    }
    
    /**
     * Get statistical overview
     */
    fun getStatistics(): CognitiveStatistics {
        val stats = hypergraph.getStats()
        val activeFragments = tensorProcessor.getActiveFragments()
        val verificationReport = verify()
        
        return CognitiveStatistics(
            totalAtoms = stats.atomCount,
            totalLinks = stats.linkCount,
            activeFragments = activeFragments.size,
            averageAttention = stats.averageAttention,
            systemHealthPercentage = verificationReport.healthPercentage,
            typeDistribution = stats.typeDistribution
        )
    }
    
    // ===============================
    // Persistence
    // ===============================

    /**
     * Snapshot of this engine's persistent state: its hypergraph and stored tensor fragments
     * (see [CognitiveEngineSnapshot] for what is and is not included).
     */
    fun snapshotState(): CognitiveEngineSnapshot = CognitiveEngineSnapshot(
        hypergraph = HypergraphPersistence.snapshot(hypergraph),
        fragments = tensorProcessor.getAllFragments().map { fragment ->
            org.ninecog.cognitive.TensorFragmentRecord(
                id = fragment.id,
                timestamp = fragment.timestamp,
                tensor = fragment.tensor.toArray().toList()
            )
        }
    )

    /**
     * Replace this engine's hypergraph and tensor fragments with [snapshot]'s. Throws
     * IllegalArgumentException for an unsupported format or inconsistent content (see
     * [HypergraphPersistence.restore]). A fragment whose id names a restored atom gets that atom
     * back as its source.
     */
    fun restoreState(snapshot: CognitiveEngineSnapshot) {
        require(snapshot.formatVersion == CognitiveEngineSnapshot.CURRENT_FORMAT_VERSION) {
            "unsupported engine snapshot format ${snapshot.formatVersion}"
        }
        HypergraphPersistence.restore(hypergraph, snapshot.hypergraph)
        tensorProcessor.clear()
        snapshot.fragments.forEach { record ->
            tensorProcessor.putFragment(
                TensorFragment(
                    id = record.id,
                    tensor = CognitiveTensor.fromArray(record.tensor.toFloatArray()),
                    timestamp = record.timestamp,
                    sourceAtom = hypergraph.getAtom(record.id)
                )
            )
        }
    }

    /** Write [snapshotState] as UTF-8 JSON to [output]; the stream is flushed, not closed. */
    fun saveState(output: OutputStream) {
        output.write(engineJson.encodeToString(CognitiveEngineSnapshot.serializer(), snapshotState()).toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /** Write [snapshotState] as JSON to [file], replacing it. */
    fun saveState(file: File) {
        file.outputStream().use { saveState(it) }
    }

    /** Read a snapshot written by [saveState] from [input] (to the end, not closed) and restore it. */
    fun restoreState(input: InputStream) {
        restoreState(engineJson.decodeFromString(CognitiveEngineSnapshot.serializer(), input.readBytes().toString(Charsets.UTF_8)))
    }

    /** Read a snapshot written by [saveState] from [file] and restore it. */
    fun restoreState(file: File) {
        file.inputStream().use { restoreState(it) }
    }

    /**
     * Remove the atom with [atomId] from the hypergraph (its links are left in place); false when no
     * such atom exists.
     */
    fun removeAtom(atomId: String): Boolean = hypergraph.removeAtom(atomId)
    
    // ===============================
    // Phase 5: Meta-Cognition & Recursive Optimization Methods
    // ===============================
    
    /**
     * Perform meta-cognitive introspection on the system
     */
    fun performMetaCognitiveIntrospection(): org.ninecog.cognitive.metacognition.IntrospectionResult {
        return metaCognitiveSystem.performIntrospection()
    }
    
    /**
     * Get meta-cognitive insights about system self-awareness
     */
    fun getMetaCognitiveInsights(): org.ninecog.cognitive.metacognition.MetaCognitiveInsights {
        return metaCognitiveSystem.getMetaCognitiveInsights()
    }
    
    /**
     * Evolve the cognitive system using evolutionary algorithms
     */
    fun evolveCognitiveSystem(): org.ninecog.cognitive.metacognition.EvolutionResult {
        return evolutionaryOptimizer.evolveSystem()
    }
    
    /**
     * Get evolutionary optimization statistics
     */
    fun getEvolutionStats(): org.ninecog.cognitive.metacognition.EvolutionStats {
        return evolutionaryOptimizer.getEvolutionStats()
    }
    
    /**
     * Perform recursive verification with self-improvement loops
     */
    fun performRecursiveVerification(): org.ninecog.cognitive.metacognition.RecursiveVerificationResult {
        return recursiveVerificationSystem.performRecursiveVerification()
    }
    
    /**
     * Get recursive verification statistics
     */
    fun getRecursiveVerificationStats(): org.ninecog.cognitive.metacognition.RecursiveVerificationStats {
        return recursiveVerificationSystem.getRecursiveVerificationStats()
    }
    
    /**
     * Get Phase 5 tensor signature: [rules, mutability, fitness, introspect]
     * Mapped to CognitiveTensor fields: [modality, depth, context, salience]
     */
    fun getPhase5TensorSignature(): CognitiveTensor {
        val metaInsights = getMetaCognitiveInsights()
        val evolutionStats = getEvolutionStats()
        val verificationStats = getRecursiveVerificationStats()
        
        // Map Phase 5 concepts to tensor dimensions
        val rules = Math.min(metaInsights.cognitiveRuleCount.toFloat() / 100.0f, 1.0f)
        val mutability = Math.min(evolutionStats.convergenceRate * 10.0f, 1.0f)
        val fitness = evolutionStats.bestOverallFitness
        val introspect = metaInsights.systemSelfAwareness
        
        // Map to actual tensor fields: modality=rules, depth=mutability, context=fitness, salience=introspect
        return CognitiveTensor(rules, mutability, fitness, introspect, 0.8f)
    }
    
    /**
     * Perform complete Phase 5 cycle: introspection, evolution, and verification
     */
    fun performPhase5Cycle(): Phase5CycleResult {
        val startTime = System.currentTimeMillis()
        
        // Step 1: Meta-cognitive introspection
        val introspectionResult = performMetaCognitiveIntrospection()
        
        // Step 2: Evolutionary optimization
        val evolutionResult = evolveCognitiveSystem()
        
        // Step 3: Recursive verification
        val verificationResult = performRecursiveVerification()
        
        val executionTime = System.currentTimeMillis() - startTime
        
        return Phase5CycleResult(
            introspection = introspectionResult,
            evolution = evolutionResult,
            verification = verificationResult,
            tensorSignature = getPhase5TensorSignature(),
            executionTime = executionTime,
            cycleHealth = calculatePhase5Health(introspectionResult, evolutionResult, verificationResult)
        )
    }

    // ========================================
    // Phase 6: Cognitive Unification Methods
    // ========================================
    
    /**
     * Capture current unified cognitive state across all phases
     */
    fun captureUnifiedCognitiveState(): UnifiedCognitiveState {
        return stateMonitor.captureUnifiedState()
    }
    
    /**
     * Verify system-wide cognitive consistency
     */
    fun verifySystemConsistency(): ConsistencyReport {
        return consistencyVerifier.verifySystemConsistency()
    }
    
    /**
     * Generate comprehensive cognitive health report
     */
    fun generateCognitiveHealthReport(): CognitiveHealthReport {
        return stateMonitor.generateHealthReport()
    }
    
    /**
     * Get system health metrics and trends
     */
    fun getSystemHealthMetrics(): SystemHealthMetrics {
        return stateMonitor.getHealthMetrics()
    }
    
    /**
     * Get Phase 6 tensor signature: [functions, tests, docs, synthesis], measured now by the
     * unified state monitor (see [UnifiedCognitiveStateMonitor.measurePhase6Signature]).
     * Captures a unified state first, so synthesis reflects the current system.
     */
    fun getPhase6TensorSignature(): CognitiveTensor {
        val state = captureUnifiedCognitiveState()
        return stateMonitor.measurePhase6Signature().toCognitiveTensor(autonomy = state.phase6Testing.validationHealth)
    }
    
    /**
     * Perform comprehensive Phase 6 validation cycle
     */
    fun performPhase6ValidationCycle(): Phase6ValidationResult {
        val startTime = System.currentTimeMillis()
        
        // Capture unified state
        val unifiedState = captureUnifiedCognitiveState()
        
        // Verify system consistency
        val consistencyReport = verifySystemConsistency()
        
        // Generate health report
        val healthReport = generateCognitiveHealthReport()
        
        // Get Phase 6 tensor signature
        val phase6Tensor = getPhase6TensorSignature()
        
        val executionTime = System.currentTimeMillis() - startTime
        
        return Phase6ValidationResult(
            unifiedState = unifiedState,
            consistencyReport = consistencyReport,
            healthReport = healthReport,
            tensorSignature = phase6Tensor,
            executionTime = executionTime,
            validationHealth = (consistencyReport.overallConsistency + healthReport.overallHealth) / 2.0f
        )
    }
    
    /**
     * Calculate overall Phase 5 system health
     */
    private fun calculatePhase5Health(
        introspection: org.ninecog.cognitive.metacognition.IntrospectionResult,
        evolution: org.ninecog.cognitive.metacognition.EvolutionResult,
        verification: org.ninecog.cognitive.metacognition.RecursiveVerificationResult
    ): Float {
        val introspectionHealth = (introspection.hypergraphComplexity + 
                                  introspection.attentionCoherence + 
                                  introspection.processingEfficiency) / 3.0f
        
        val evolutionHealth = Math.min(1.0f, evolution.bestFitness + 0.2f)
        
        val verificationHealth = verification.systemHealth
        
        return (introspectionHealth + evolutionHealth + verificationHealth) / 3.0f
    }

    /** Time crystal modulation constants. */
    companion object {
        /** Longest interval [advanceTimeCrystal] integrates in one call (10 minutes). */
        const val MAX_CRYSTAL_ADVANCE_SECONDS: Double = 600.0

        /** Attention spreading gain for a universal [rhythm] (0..1): `0.5 + rhythm`, 0.5..1.5. */
        fun attentionGain(rhythm: Double): Double = 0.5 + rhythm.coerceIn(0.0, 1.0)
    }
}

/**
 * Result of processing operations
 */
sealed class ProcessingResult {
    /** Successful outcome with a message and any atoms it produced. */
    data class Success(
        val message: String,
        val atoms: List<Atom> = emptyList()
    ) : ProcessingResult()
    
    /** Failed outcome carrying an error message. */
    data class Failure(
        val error: String
    ) : ProcessingResult()
    
    /** Factory helpers for [Success] and [Failure]. */
    companion object {
        fun success(message: String, atoms: List<Atom> = emptyList()) = Success(message, atoms)
        fun failure(error: String) = Failure(error)
    }
}

/**
 * Current state of the cognitive system
 */
data class CognitiveState(
    val tensors: List<CognitiveTensor>,
    val atomCount: Int,
    val fragmentCount: Int,
    val systemHealth: org.ninecog.cognitive.verification.SystemHealth,
    val averageAttention: Float
)

/**
 * Statistical overview of the cognitive system
 */
data class CognitiveStatistics(
    val totalAtoms: Int,
    val totalLinks: Int,
    val activeFragments: Int,
    val averageAttention: Float,
    /** Fraction of verified components that passed, 0..1 (despite the name). */
    val systemHealthPercentage: Float,
    val typeDistribution: Map<AtomType, Int>
)

/**
 * Visualization format options
 */
enum class VisualizationFormat {
    SUMMARY,
    HYPERGRAPH,
    DOT_GRAPH,
    CSV_EXPORT
}

/**
 * Phase 5 cycle result combining meta-cognition, evolution, and verification
 */
data class Phase5CycleResult(
    val introspection: org.ninecog.cognitive.metacognition.IntrospectionResult,
    val evolution: org.ninecog.cognitive.metacognition.EvolutionResult,
    val verification: org.ninecog.cognitive.metacognition.RecursiveVerificationResult,
    val tensorSignature: CognitiveTensor,
    val executionTime: Long,
    val cycleHealth: Float
)

/**
 * Phase 6 validation result
 */
data class Phase6ValidationResult(
    val unifiedState: UnifiedCognitiveState,
    val consistencyReport: ConsistencyReport,
    val healthReport: CognitiveHealthReport,
    val tensorSignature: CognitiveTensor,
    val executionTime: Long,
    val validationHealth: Float
)