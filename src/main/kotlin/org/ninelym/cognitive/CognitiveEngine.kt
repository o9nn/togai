package org.ninelym.cognitive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import org.ninelym.cognitive.hypergraph.Hypergraph
import org.ninelym.cognitive.hypergraph.Atom
import org.ninelym.cognitive.hypergraph.AtomType
import org.ninelym.cognitive.hypergraph.TruthValue
import org.ninelym.cognitive.hypergraph.AttentionValue
import org.ninelym.cognitive.hypergraph.HyperLink
import org.ninelym.cognitive.hypergraph.LinkType
import org.ninelym.cognitive.scheme.SchemeCognitiveGrammar
import org.ninelym.cognitive.tensor.TensorFragmentProcessor
import org.ninelym.cognitive.verification.CognitiveVerificationSystem
import org.ninelym.cognitive.visualization.CognitiveVisualizer
import org.ninelym.cognitive.ecan.ECANKernel
import org.ninelym.cognitive.ecan.ECANScheduler
import org.ninelym.cognitive.ecan.ECANTask
import org.ninelym.cognitive.metacognition.MetaCognitivePathwaySystem
import org.ninelym.cognitive.metacognition.EvolutionaryOptimizer
import org.ninelym.cognitive.metacognition.RecursiveVerificationSystem
import org.ninelym.ai.OnDeviceAIProcessor
import org.ninelym.ai.Character
import org.ninelym.ai.ConversationContext
import org.ninelym.ai.ImageStyle
import org.ninelym.cognitive.unification.*

/** Minimum total importance for an atom to appear in CognitiveState.tensors. */
private const val ACTIVE_TENSOR_THRESHOLD = 0.1f

/**
 * Main cognitive engine integrating Phase 1, 2, 5, and 6 components
 * 
 * Provides unified interface for cognitive primitives, foundational
 * hypergraph encoding, ECAN attention allocation system, recursive
 * meta-cognition with evolutionary optimization, and comprehensive
 * testing with cognitive unification.
 */
class CognitiveEngine(
    private val hypergraph: Hypergraph = Hypergraph()
) {
    
    private val schemeGrammar = SchemeCognitiveGrammar()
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
    
    // AI Integration components
    private val aiProcessor = OnDeviceAIProcessor()
    
    /**
     * Process Scheme expression and add to hypergraph
     */
    fun processSchemeExpression(expression: String): ProcessingResult {
        return try {
            val atoms = schemeGrammar.parseExpression(expression)
            val addedAtoms = mutableListOf<Atom>()
            
            atoms.forEach { atom ->
                if (hypergraph.addAtom(atom)) {
                    addedAtoms.add(atom)
                    // Create tensor fragment for each atom
                    tensorProcessor.atomToFragment(atom)
                }
            }
            
            ProcessingResult.success(
                message = "Processed ${addedAtoms.size} atoms from expression",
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

    /** Runs one ECAN attention allocation cycle (rent collection, fund distribution and attention spreading) via the engine's [ECANKernel]. */
    fun runAttentionCycle(): org.ninelym.cognitive.ecan.AttentionAllocationResult {
        return ecanKernel.runAttentionCycle()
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
    
    /** Renders atoms as a Scheme-style expression: all atoms of [atomType] when given, otherwise the first CONCEPT atom repeated once per active tensor above 0.3 (a placeholder lookup, not a real tensor-to-atom mapping). */
    fun generateSchemeExpression(atomType: AtomType? = null): String {
        val atoms = if (atomType != null) {
            hypergraph.getAtomsByType(atomType)
        } else {
            hypergraph.getActiveTensors(0.3f).mapNotNull { tensor ->
                // Find corresponding atom (simplified approach)
                hypergraph.getAtomsByType(AtomType.CONCEPT).firstOrNull()
            }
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
    fun verify(): org.ninelym.cognitive.verification.SystemVerificationReport {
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
    fun performAttentionAllocation(): org.ninelym.cognitive.ecan.AttentionAllocationResult {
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
        executor: org.ninelym.cognitive.ecan.TaskExecutor,
        deadline: Long? = null
    ): String {
        val ecanTask = org.ninelym.cognitive.ecan.ECANTask(tasks, attention, priority, resources)
        return ecanScheduler.scheduleTask(name, ecanTask, executor, deadline)
    }
    
    /**
     * Process scheduled ECAN tasks
     */
    fun processECANTasks(): org.ninelym.cognitive.ecan.SchedulingResult {
        return ecanScheduler.processTasks()
    }
    
    /**
     * Convert cognitive tensor to ECAN task representation
     */
    fun tensorToECANTask(tensor: CognitiveTensor): org.ninelym.cognitive.ecan.ECANTask {
        return ecanKernel.tensorToECANTask(tensor)
    }
    
    /**
     * Convert ECAN task to cognitive tensor
     */
    fun ecanTaskToTensor(task: org.ninelym.cognitive.ecan.ECANTask, context: Float = 0.5f): CognitiveTensor {
        return ecanKernel.ecanTaskToTensor(task, context)
    }
    
    /**
     * Perform activation spreading across the cognitive mesh
     */
    fun performActivationSpreading(
        initialAtomIds: List<String>,
        spreadingStrength: Float = 0.8f,
        maxDepth: Int = 3
    ): org.ninelym.cognitive.hypergraph.ActivationSpreadingResult {
        return hypergraph.performActivationSpreading(initialAtomIds, spreadingStrength, maxDepth)
    }
    
    /**
     * Get mesh connectivity analysis
     */
    fun getMeshConnectivity(minAttention: Float = 0.3f): org.ninelym.cognitive.hypergraph.MeshConnectivityResult {
        return hypergraph.getMeshConnectivity(minAttention)
    }
    
    /**
     * Run ECAN-specific verification
     */
    fun verifyECAN(): org.ninelym.cognitive.verification.ECANVerificationReport {
        return verificationSystem.verifyECANSystem(hypergraph, ecanKernel)
    }
    
    /**
     * Get ECAN system statistics
     */
    fun getECANStats(): org.ninelym.cognitive.ecan.ECANStats {
        return ecanKernel.getECANStats()
    }
    
    /**
     * Get ECAN scheduler statistics
     */
    fun getECANSchedulerStats(): org.ninelym.cognitive.ecan.SchedulerStats {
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
    // AI Integration Methods
    // ===============================
    
    /**
     * Initialize AI capabilities with cognitive integration
     */
    fun initializeAI(modelPath: String = "/models"): Boolean {
        return aiProcessor.initialize(modelPath)
    }
    
    /**
     * Process natural language through cognitive AI pipeline
     */
    suspend fun processNaturalLanguage(
        input: String,
        character: Character? = null,
        context: ConversationContext = ConversationContext.DEFAULT
    ): org.ninelym.ai.AIResponse {
        // First process through cognitive architecture
        val cognitiveResult = processSchemeExpression("(input \"$input\")")
        
        // Then through AI processor with cognitive context
        val aiResponse = aiProcessor.processLanguageInput(input, character, context)
        
        // Integrate AI response back into cognitive system
        when (aiResponse) {
            is org.ninelym.ai.AIResponse.Success -> {
                val responseTensor = CognitiveTensor(
                    modality = aiResponse.confidenceScore,
                    depth = 0.8f,
                    context = 0.7f,
                    salience = aiResponse.confidenceScore,
                    autonomyIndex = character?.autonomyLevel ?: 0.5f
                )
                
                addCognitivePrimitive(
                    name = "ai-response-${System.currentTimeMillis()}",
                    type = AtomType.EVALUATION,
                    tensor = responseTensor
                )
            }
            is org.ninelym.ai.AIResponse.Error -> {
                // Log error but don't add to cognitive system
            }
        }
        
        return aiResponse
    }
    
    /**
     * Generate image through cognitive-enhanced AI pipeline
     */
    suspend fun generateImage(
        prompt: String,
        style: ImageStyle = ImageStyle.DEFAULT,
        character: Character? = null
    ): org.ninelym.ai.ImageGenerationResult {
        // Process prompt through cognitive system first
        val cognitiveContext = processSchemeExpression("(image-prompt \"$prompt\")")
        
        // Generate image through AI processor
        val result = aiProcessor.generateImage(prompt, style, character)
        
        // Integrate successful generation into cognitive system
        when (result) {
            is org.ninelym.ai.ImageGenerationResult.Success -> {
                val imageTensor = CognitiveTensor(
                    modality = 0.9f, // High modality for visual content
                    depth = 0.7f,
                    context = 0.6f,
                    salience = 0.8f,
                    autonomyIndex = character?.autonomyLevel ?: 0.5f
                )
                
                addCognitivePrimitive(
                    name = "generated-image-${result.image.id}",
                    type = AtomType.CONCEPT,
                    tensor = imageTensor
                )
            }
            is org.ninelym.ai.ImageGenerationResult.Error -> {
                // Log error
            }
        }
        
        return result
    }
    
    /**
     * Create AI character with cognitive personality modeling
     */
    fun createCognitiveCharacter(
        name: String,
        personality: String,
        traits: Map<String, Float>,
        backstory: String = ""
    ): Character {
        val character = aiProcessor.createCharacter(name, personality, traits, backstory)
        
        // Create cognitive representation of character
        val characterTensor = CognitiveTensor(
            modality = traits["creativity"] ?: 0.5f,
            depth = traits["intelligence"] ?: 0.5f,
            context = traits["empathy"] ?: 0.5f,
            salience = traits.values.average().toFloat(),
            autonomyIndex = character.autonomyLevel
        )
        
        addCognitivePrimitive(
            name = "character-${character.id}",
            type = AtomType.CONCEPT,
            tensor = characterTensor
        )
        
        return character
    }
    
    /**
     * Get AI system integration statistics
     */
    fun getAIIntegrationStats(): AIIntegrationStats {
        val aiStats = aiProcessor.getSystemStats()
        val cognitiveStats = getStatistics()
        
        return AIIntegrationStats(
            aiSystemStats = aiStats,
            cognitiveSystemStats = cognitiveStats,
            integrationHealth = calculateIntegrationHealth(),
            totalProcessingNodes = cognitiveStats.totalAtoms + aiStats.activeCharacters,
            crossSystemConnections = calculateCrossSystemConnections()
        )
    }
    
    /**
     * Perform cognitive-AI system optimization
     */
    fun optimizeIntegratedSystem() {
        // Optimize cognitive components
        optimize()
        
        // Optimize AI components: enforce data retention and drop cached images
        aiProcessor.optimize()
        
        // Perform cross-system optimization
        performCrossSystemOptimization()
    }
    
    private fun calculateIntegrationHealth(): Float {
        val cognitiveHealth = verify().healthPercentage
        val aiPrivacyScore = aiProcessor.getSystemStats().privacyScore
        
        return (cognitiveHealth + aiPrivacyScore) / 2.0f
    }
    
    private fun calculateCrossSystemConnections(): Int {
        // Count atoms that represent AI entities (characters, responses, images)
        return hypergraph.getAtomsByType(AtomType.CONCEPT).count { atom ->
            atom.name.contains("character-") || 
            atom.name.contains("ai-response-") || 
            atom.name.contains("generated-image-")
        }
    }
    
    private fun performCrossSystemOptimization() {
        // Remove old AI-related cognitive primitives that are no longer relevant
        val oldAIAtoms = hypergraph.getAtomsByType(AtomType.EVALUATION).filter { atom ->
            atom.name.contains("ai-response-") && 
            (System.currentTimeMillis() - atom.name.substringAfterLast("-").toLongOrNull()!!) > 3600000 // 1 hour old
        }
        
        oldAIAtoms.forEach { atom ->
            hypergraph.removeAtom(atom.id)
        }
    }
    
    // ===============================
    // Phase 5: Meta-Cognition & Recursive Optimization Methods
    // ===============================
    
    /**
     * Perform meta-cognitive introspection on the system
     */
    fun performMetaCognitiveIntrospection(): org.ninelym.cognitive.metacognition.IntrospectionResult {
        return metaCognitiveSystem.performIntrospection()
    }
    
    /**
     * Get meta-cognitive insights about system self-awareness
     */
    fun getMetaCognitiveInsights(): org.ninelym.cognitive.metacognition.MetaCognitiveInsights {
        return metaCognitiveSystem.getMetaCognitiveInsights()
    }
    
    /**
     * Evolve the cognitive system using evolutionary algorithms
     */
    fun evolveCognitiveSystem(): org.ninelym.cognitive.metacognition.EvolutionResult {
        return evolutionaryOptimizer.evolveSystem()
    }
    
    /**
     * Get evolutionary optimization statistics
     */
    fun getEvolutionStats(): org.ninelym.cognitive.metacognition.EvolutionStats {
        return evolutionaryOptimizer.getEvolutionStats()
    }
    
    /**
     * Perform recursive verification with self-improvement loops
     */
    fun performRecursiveVerification(): org.ninelym.cognitive.metacognition.RecursiveVerificationResult {
        return recursiveVerificationSystem.performRecursiveVerification()
    }
    
    /**
     * Get recursive verification statistics
     */
    fun getRecursiveVerificationStats(): org.ninelym.cognitive.metacognition.RecursiveVerificationStats {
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
        introspection: org.ninelym.cognitive.metacognition.IntrospectionResult,
        evolution: org.ninelym.cognitive.metacognition.EvolutionResult,
        verification: org.ninelym.cognitive.metacognition.RecursiveVerificationResult
    ): Float {
        val introspectionHealth = (introspection.hypergraphComplexity + 
                                  introspection.attentionCoherence + 
                                  introspection.processingEfficiency) / 3.0f
        
        val evolutionHealth = Math.min(1.0f, evolution.bestFitness + 0.2f)
        
        val verificationHealth = verification.systemHealth
        
        return (introspectionHealth + evolutionHealth + verificationHealth) / 3.0f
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
    val systemHealth: org.ninelym.cognitive.verification.SystemHealth,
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
 * AI Integration statistics combining cognitive and AI metrics
 */
data class AIIntegrationStats(
    val aiSystemStats: org.ninelym.ai.AISystemStats,
    val cognitiveSystemStats: CognitiveStatistics,
    val integrationHealth: Float,
    val totalProcessingNodes: Int,
    val crossSystemConnections: Int
)

/**
 * Phase 5 cycle result combining meta-cognition, evolution, and verification
 */
data class Phase5CycleResult(
    val introspection: org.ninelym.cognitive.metacognition.IntrospectionResult,
    val evolution: org.ninelym.cognitive.metacognition.EvolutionResult,
    val verification: org.ninelym.cognitive.metacognition.RecursiveVerificationResult,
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