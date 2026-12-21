package org.ninelym.cognitive.metacognition

import org.ninelym.cognitive.hypergraph.*
import org.ninelym.cognitive.ecan.ECANKernel
import org.ninelym.cognitive.CognitiveTensor
import org.junit.Test
import org.junit.Assert.*
import org.junit.Before

/**
 * Comprehensive test suite for RecursiveVerificationSystem
 * 
 * Phase 6.1: Deep Testing Protocols for recursive verification
 */
class RecursiveVerificationSystemTest {
    
    private lateinit var hypergraph: Hypergraph
    private lateinit var ecanKernel: ECANKernel
    private lateinit var metaSystem: MetaCognitivePathwaySystem
    private lateinit var optimizer: EvolutionaryOptimizer
    private lateinit var verificationSystem: RecursiveVerificationSystem
    
    @Before
    fun setUp() {
        hypergraph = Hypergraph()
        ecanKernel = ECANKernel(hypergraph)
        metaSystem = MetaCognitivePathwaySystem(hypergraph, ecanKernel)
        optimizer = EvolutionaryOptimizer(hypergraph, ecanKernel, metaSystem)
        verificationSystem = RecursiveVerificationSystem(
            hypergraph, ecanKernel, org.ninelym.cognitive.verification.CognitiveVerificationSystem(), metaSystem, optimizer
        )
        
        // Set up test verification environment
        setupTestVerificationEnvironment()
    }
    
    private fun setupTestVerificationEnvironment() {
        // Create a cognitive system with verifiable properties
        val verifiableAtoms = (1..25).map { i ->
            Atom(
                id = "verify_atom_$i",
                type = AtomType.values()[i % AtomType.values().size],
                name = "verifiable_element_$i",
                truthValue = TruthValue(0.6f + (i % 5) * 0.08f, 0.9f),
                attentionValue = AttentionValue(0.5f + (i % 4) * 0.1f, 0.8f)
            )
        }
        
        verifiableAtoms.forEach { hypergraph.addAtom(it) }
        
        // Create predictable link patterns for verification
        for (i in 0 until verifiableAtoms.size - 1) {
            if (i % 3 == 0) {
                hypergraph.addLink(HyperLink("verification_link_$i", LinkType.SIMILARITY, listOf(verifiableAtoms[i].id, verifiableAtoms[i + 1].id)))
            }
        }
        
        // Establish baseline cognitive state
        repeat(3) {
            ecanKernel.runAttentionCycle()
            metaSystem.performIntrospection()
        }
    }
    
    /** All levels of a recursive verification, top level first. */
    private fun levels(result: RecursiveVerificationResult) = generateSequence(result) { it.nextLevel }.toList()

    @Test
    fun testBasicRecursiveVerification() {
        val result = verificationSystem.performRecursiveVerification()
        
        assertTrue("Should verify multiple layers", result.subVerifications.isNotEmpty())
        assertTrue("Execution time should be non-negative", result.executionTime >= 0)
        assertTrue("Overall system health should be measurable", 
                   result.systemHealth >= 0.0f && result.systemHealth <= 1.0f)
    }
    
    @Test
    fun testVerificationLayers() {
        val result = verificationSystem.performRecursiveVerification()
        
        assertEquals(
            listOf("Basic System Verification", "Meta-Cognitive Verification", "Evolutionary Verification", "Meta-Meta Verification"),
            result.subVerifications.map { it.layerName }
        )
        for (layer in result.subVerifications) {
            assertTrue("Layer should have valid health", layer.health >= 0.0f && layer.health <= 1.0f)
            assertTrue("Layer should have valid confidence", layer.confidence >= 0.0f && layer.confidence <= 1.0f)
        }
    }
    
    @Test
    fun testVerificationStatus() {
        val result = verificationSystem.performRecursiveVerification()
        
        assertTrue("Verification status should be valid", result.verificationStatus in VerificationStatus.values())
        // A completed run reports the status of its deepest level
        assertEquals(levels(result).last().verificationStatus, result.verificationStatus)
    }
    
    @Test
    fun testFeedbackActions() {
        val result = verificationSystem.performRecursiveVerification()
        
        for (action in levels(result).flatMap { it.feedbackActions }) {
            assertTrue("Action should be named", action.action.isNotEmpty())
            assertTrue("Action should have description", action.description.isNotEmpty())
            assertTrue("Impact should be bounded", action.impact in -1.0f..1.0f)
        }
    }
    
    @Test
    fun testRecursiveDepth() {
        val result = verificationSystem.performRecursiveVerification()
        val all = levels(result)
        
        // Depths increase by one per recursion
        all.forEachIndexed { i, level -> assertEquals(i, level.depth) }
        if (result.verificationStatus == VerificationStatus.NEEDS_RECURSION) {
            assertTrue("Needing recursion should have produced a deeper level", all.size >= 2)
        }
    }
    
    @Test
    fun testMetaVerification() {
        val result = verificationSystem.performRecursiveVerification()
        
        // The verification of the verification process itself is always present
        assertTrue(result.subVerifications.any { it.layerName == "Meta-Meta Verification" })
    }
    
    @Test
    fun testSelfImprovementLoop() {
        val initialHealth = verificationSystem.performRecursiveVerification().systemHealth
        val improvedResult = verificationSystem.performRecursiveVerification()
        
        assertTrue("Self-improvement should not degrade system",
                   improvedResult.systemHealth >= initialHealth - 0.1f)
    }
    
    @Test
    fun testVerificationConsistency() {
        val results = (1..3).map { verificationSystem.performRecursiveVerification() }
        
        val healthValues = results.map { it.systemHealth }
        val healthRange = healthValues.maxOrNull()!! - healthValues.minOrNull()!!
        assertTrue("Verification results should be consistent", healthRange < 0.3f)
        
        val layerCounts = results.map { it.subVerifications.size }
        assertTrue("Layer counts should be consistent", layerCounts.distinct().size == 1)
    }
    
    @Test
    fun testVerificationUnderStress() {
        val stressAtoms = (1..150).map { i ->
            Atom(
                id = "stress_verify_$i",
                type = AtomType.values()[i % AtomType.values().size],
                name = "stress_element_$i",
                truthValue = TruthValue(kotlin.random.Random.nextFloat(), kotlin.random.Random.nextFloat()),
                attentionValue = AttentionValue(kotlin.random.Random.nextFloat(), kotlin.random.Random.nextFloat())
            )
        }
        stressAtoms.forEach { hypergraph.addAtom(it) }
        
        val startTime = System.currentTimeMillis()
        val result = verificationSystem.performRecursiveVerification()
        val endTime = System.currentTimeMillis()
        
        assertTrue("Should complete verification in reasonable time", endTime - startTime < 15000)
        assertTrue("Should maintain verification quality under stress", result.systemHealth >= 0.0f)
    }
    
    @Test
    fun testVerificationStatistics() {
        verificationSystem.performRecursiveVerification()
        val stats = verificationSystem.getRecursiveVerificationStats()
        
        assertTrue("Should record verifications", stats.totalVerifications >= 1)
        assertTrue("Should track verification depth", stats.averageRecursionDepth >= 0.0f)
        assertTrue("Should track verification health", stats.averageSystemHealth >= 0.0f)
        assertTrue("Should track feedback actions", stats.totalFeedbackActions >= 0)
    }
    
    @Test
    fun testVerificationIntegration() {
        metaSystem.performIntrospection()
        optimizer.evolveSystem()
        
        val result = verificationSystem.performRecursiveVerification()
        
        assertTrue("Should verify introspection results", 
                   result.subVerifications.any { it.layerName == "Meta-Cognitive Verification" })
        assertTrue("Should verify evolution results",
                   result.subVerifications.any { it.layerName == "Evolutionary Verification" })
    }

    @Test
    fun testLayerExceptionSetsErrorStatus() {
        verificationSystem.beforeLayer = { name -> if (name == "Evolutionary Verification") throw IllegalStateException("boom") }
        
        val result = verificationSystem.performRecursiveVerification()
        
        assertEquals(VerificationStatus.ERROR, result.verificationStatus)
        assertNull("An errored pass does not recurse", result.nextLevel)
        val failed = result.subVerifications.single { it.layerName == "Evolutionary Verification" }
        assertEquals(0.0f, failed.confidence, 0f)
        assertTrue(failed.issues.single().contains("IllegalStateException: boom"))
    }
    
    @Test
    fun testLayerConfidenceReflectsData() {
        val first = verificationSystem.performRecursiveVerification()
        // No generations had run before the first pass and there was no verification history
        assertEquals(0.0f, first.subVerifications.single { it.layerName == "Meta-Meta Verification" }.confidence, 0f)
        val basic = first.subVerifications.single { it.layerName == "Basic System Verification" }
        val atoms = hypergraph.getStats().atomCount
        assertTrue("Basic confidence grows with atoms checked", basic.confidence > 0.5f && atoms > 10)
        
        val later = verificationSystem.performRecursiveVerification()
        assertTrue("History accumulates, so meta-meta confidence rises",
                   later.subVerifications.single { it.layerName == "Meta-Meta Verification" }.confidence > 0f)
    }
    
    @Test
    fun testFeedbackImpactIsMeasured() {
        // A dangling link lowers measured health; the repair feedback should raise it back
        hypergraph.addAtom(Atom("gone", AtomType.CONCEPT, "gone"))
        hypergraph.addLink(HyperLink("dangling", LinkType.SIMILARITY, listOf("verify_atom_1", "gone")))
        hypergraph.removeAtom("gone")
        val before = verificationSystem.measureSystemHealth()
        
        val result = verificationSystem.performRecursiveVerification()
        val all = levels(result).flatMap { it.feedbackActions }
        
        assertTrue("The dangling link was repaired", hypergraph.findDanglingLinks().isEmpty())
        assertTrue(verificationSystem.measureSystemHealth() > before)
        val repair = all.first { it.impact > 0f }
        assertTrue(repair.successful)
        assertTrue("Impact and description come from measured health: ${repair.description}", repair.description.contains("health"))
        // Recommendations with no automated remedy say so rather than claiming success
        all.filter { it.description.startsWith("No automated remedy") }.forEach {
            assertFalse(it.successful)
            assertEquals(0.0f, it.impact, 0f)
        }
    }
    
    @Test
    fun testFeedbackLoopsCloseWhenObserved() {
        verificationSystem.performRecursiveVerification()
        val loops = verificationSystem.getFeedbackLoops()
        assertTrue(loops.isNotEmpty())
        // Only the loops from the deepest pass are still waiting for a follow-up reading
        val open = loops.filter { it.monitored }
        assertEquals(verificationSystem.getRecursiveVerificationStats().activeFeedbackLoops, open.size)
        assertTrue(loops.filterNot { it.monitored }.all { it.followUpHealth != null })
        
        verificationSystem.performRecursiveVerification()
        assertTrue("The next pass observed the earlier loops", open.all { !it.monitored && it.followUpHealth != null })
    }
    
    @Test
    fun testFiredRulesReportFindings() {
        // On the first pass the meta-meta and (possibly) evolutionary layers have no data, so mean confidence is low
        val result = verificationSystem.performRecursiveVerification()
        val confidence = result.subVerifications.map { it.confidence }.average()
        if (confidence < 0.5) {
            assertTrue(result.insights.any { it.startsWith("Rule confidence_validation:") && it.contains("Meta-Meta Verification") })
        }
    }
}
