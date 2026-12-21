package org.ninelym.layla.phase2

import org.ninelym.layla.LaylaAssistant
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.Assert.*

/**
 * Phase 2 Integration Test
 * Tests integration of all Phase 2 enhancement services
 */
class Phase2IntegrationTest {
    
    private lateinit var layla: LaylaAssistant
    
    /** The assistant's services talk to served models (TOGAI_LLM_*); skipped without one. */
    @Before
    fun setup() {
        org.junit.Assume.assumeTrue("no live model configured", org.ninelym.llm.ModelEndpointConfig.fromEnvironment() != null)
        layla = LaylaAssistant()
    }
    
    private fun requireImageModel() =
        org.junit.Assume.assumeTrue("TOGAI_MEDIA_BASE_URL not set", System.getenv("TOGAI_MEDIA_BASE_URL") != null)
    
    @After
    fun teardown() {
        if (::layla.isInitialized) layla.shutdown()
    }
    
    @Test
    fun `test Phase 1 initialization`(): Unit = runBlocking {
        val result = layla.initializePhase1()
        assertTrue("Phase 1 should initialize successfully", result.isSuccess)
    }
    
    @Test
    fun `test Phase 2 initialization`(): Unit = runBlocking {
        layla.initializePhase1()
        val result = layla.initializePhase2()
        assertTrue("Phase 2 should initialize successfully", result.isSuccess)
    }
    
    @Test
    fun `test full initialization`(): Unit = runBlocking {
        val result = layla.initialize()
        assertTrue("Full initialization should succeed", result.isSuccess)
    }
    
    @Test
    fun `test Stable Diffusion service access`(): Unit = runBlocking {
        requireImageModel()
        layla.initialize()
        
        val sdService = layla.getStableDiffusionService()
        assertNotNull("Stable Diffusion service should be accessible", sdService)
        
        val result = sdService.generateImage("Test image")
        assertTrue("Image generation should work", result.isSuccess)
    }
    
    @Test
    fun `test Voice services access`(): Unit = runBlocking {
        layla.initialize()
        
        val voiceInput = layla.voiceInputService
        val voiceOutput = layla.voiceOutputService
        
        assertNotNull("Voice input service should be accessible", voiceInput)
        assertNotNull("Voice output service should be accessible", voiceOutput)
    }
    
    @Test
    fun `test Character service access`(): Unit = runBlocking {
        layla.initialize()
        
        val characterService = layla.characterService
        assertNotNull("Character service should be accessible", characterService)
        
        val characters = characterService.getAvailableCharacters()
        assertTrue("Should have available characters", characters.isNotEmpty())
    }
    
    @Test
    fun `test Tasker service access`(): Unit = runBlocking {
        layla.initialize()
        
        val taskerService = layla.taskerService
        assertNotNull("Tasker service should be accessible", taskerService)
        
        val actions = taskerService.getAvailableActions()
        assertTrue("Should have available actions", actions.isNotEmpty())
    }
    
    @Test
    fun `test Calendar service access`(): Unit = runBlocking {
        layla.initialize()
        
        val calendarService = layla.calendarService
        assertNotNull("Calendar service should be accessible", calendarService)
        
        // Without an Android context there is no device calendar: the service says so
        val calendars = calendarService.getCalendars()
        assertTrue("Calendar access without a context should fail clearly", calendars.isFailure)
    }
    
    @Test
    fun `test Task Manager service access`(): Unit = runBlocking {
        layla.initialize()
        
        val taskManager = layla.taskManagerService
        assertNotNull("Task manager should be accessible", taskManager)
        
        val stats = taskManager.getQueueStatistics()
        assertNotNull("Queue statistics should be available", stats)
    }
    
    @Test
    fun `test multi-modal workflow - text to image`(): Unit = runBlocking {
        requireImageModel()
        layla.initialize()
        
        // Start a chat conversation
        val conversationId = layla.startChat("I'd like to generate an image")
        assertTrue("Chat should start successfully", conversationId != null)
        
        // Generate image based on prompt
        val sdService = layla.getStableDiffusionService()
        val imageResult = sdService.generateImage("A serene landscape")
        
        assertTrue("Image generation should succeed", imageResult.isSuccess)
    }
    
    @Test
    fun `test multi-modal workflow - voice to character response`(): Unit = runBlocking {
        layla.initialize()
        
        // Set active character
        val characterService = layla.characterService
        characterService.setActiveCharacter("creative")
        
        // Simulate voice input
        val voiceInput = layla.voiceInputService
        val recordSession = voiceInput.startRecording()
        
        if (recordSession.isSuccess) {
            val transcript = voiceInput.stopRecording(recordSession.getOrThrow())
            
            if (transcript.isSuccess) {
                // Generate character response with TTS
                val voiceOutput = layla.voiceOutputService
                val speakResult = voiceOutput.speak(
                    "I understood your message",
                    characterId = "creative"
                )
                
                assertTrue("Voice output should succeed", speakResult.isSuccess)
            }
        }
    }
    
    @Test
    fun `test automation workflow - calendar to task`(): Unit = runBlocking {
        layla.initialize()
        
        // Without an Android context there is no device calendar to add the event to
        val calendarService = layla.calendarService
        val eventResult = calendarService.createEventFromNaturalLanguage(
            "Team meeting tomorrow at 2pm"
        )
        
        assertTrue("Event creation without a device calendar should fail", eventResult.isFailure)
        
        // Schedule reminder task
        val taskManager = layla.taskManagerService
        val taskResult = taskManager.scheduleTask(
            name = "Meeting reminder",
            executeAfter = 3600000L // 1 hour before
        ) {
            org.ninelym.layla.taskmgr.TaskResult(true, "Reminder sent")
        }
        
        assertTrue("Task scheduling should succeed", taskResult.isSuccess)
    }
    
    @Test
    fun `test Tasker automation workflow`(): Unit = runBlocking {
        requireImageModel()
        layla.initialize()
        
        val taskerService = layla.taskerService
        
        // Execute AI inference action
        val inferenceResult = taskerService.executeAction(
            "ai_inference",
            mapOf("prompt" to "Analyze sentiment of this text")
        )
        
        assertTrue("Action execution should succeed", inferenceResult.isSuccess)
        
        // Execute image generation action
        val imageResult = taskerService.executeAction(
            "generate_image",
            mapOf("prompt" to "Mountain landscape")
        )
        
        assertTrue("Image generation action should succeed", imageResult.isSuccess)
    }
    
    @Test
    fun `test Phase 2 without Phase 1 initializes Phase 1 automatically`(): Unit = runBlocking {
        val result = layla.initializePhase2()
        assertTrue("Phase 2 should auto-initialize Phase 1", result.isSuccess)
    }
    
    @Test
    fun `test all Phase 2 services integrated properly`(): Unit = runBlocking {
        layla.initialize()
        
        // Verify all Phase 2 services are accessible
        assertNotNull(layla.getStableDiffusionService())
        assertNotNull(layla.voiceInputService)
        assertNotNull(layla.voiceOutputService)
        assertNotNull(layla.characterService)
        assertNotNull(layla.taskerService)
        assertNotNull(layla.calendarService)
        assertNotNull(layla.taskManagerService)
    }
}
