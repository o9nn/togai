package org.ninelym.evolution

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.optimization.MemoryOptimizer
import org.ninelym.optimization.MemoryStatistics
import org.ninelym.optimization.PerformanceMonitor
import org.ninelym.quantum.QuantumNeuralProcessor
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/**
 * Availability is checked per request against the right endpoint, and concurrent modality results
 * are all kept. Model servers are real local HTTP servers.
 */
@RunWith(RobolectricTestRunner::class)
class MultimodalOrchestratorTest {

    private val chatServer = ChatCompletionsServer(reply = { "language reply" })
    private val mediaServer = ChatCompletionsServer(models = listOf("stable-diffusion"))

    @Volatile private var chatUrl = ChatCompletionsServer.deadUrl()
    @Volatile private var mediaUrl = ChatCompletionsServer.deadUrl()

    private fun orchestrator(): MultimodalOrchestrator {
        val memory = mockk<MemoryOptimizer> {
            every { memoryStats } returns MutableStateFlow(MemoryStatistics(availableMemoryMB = 4096))
        }
        val monitor = mockk<PerformanceMonitor> {
            coEvery { measureOperation<Any?>(any(), any()) } coAnswers { secondArg<suspend () -> Any?>().invoke() }
        }
        return MultimodalOrchestrator(
            memory, monitor, QuantumNeuralProcessor(),
            modelProvider = { Result.success<LanguageModel>(OpenAICompatibleModel(ModelEndpointConfig(chatUrl, "test-model", timeoutSeconds = 5))) },
            mediaEndpointProvider = { Result.success(OpenAICompatibleModel(ModelEndpointConfig(mediaUrl, "stable-diffusion", timeoutSeconds = 5))) }
        )
    }

    @After
    fun tearDown() {
        chatServer.close()
        mediaServer.close()
    }

    @Test
    fun `a model that starts after initialization is used`(): Unit = runBlocking {
        val orchestrator = orchestrator()
        orchestrator.initialize()
        assertFalse(orchestrator.getCapabilities().languageProcessing)

        val before = orchestrator.processMultimodal(MultimodalRequest(textInput = "hi"))
        assertFalse(before.success)
        assertTrue(before.error!!, before.error!!.contains("language model"))

        chatUrl = chatServer.baseUrl // the model server comes up
        val after = orchestrator.processMultimodal(MultimodalRequest(textInput = "hi"))
        assertTrue(after.error ?: "", after.success)
        assertEquals("language reply", (after.results[Modality.LANGUAGE] as LanguageResult).response)
        assertTrue(orchestrator.getCapabilities().languageProcessing)
    }

    @Test
    fun `image and speech availability is the media endpoint's, not the chat endpoint's`(): Unit = runBlocking {
        chatUrl = chatServer.baseUrl
        val orchestrator = orchestrator()
        orchestrator.initialize()
        val withoutMedia = orchestrator.checkAvailability()
        assertTrue(withoutMedia.languageProcessing)
        assertFalse("chat endpoint up must not make image generation available", withoutMedia.imageGeneration)
        assertFalse(withoutMedia.speechProcessing)

        val response = orchestrator.processMultimodal(MultimodalRequest(textInput = "hi", imagePrompt = "a cat"))
        assertFalse(response.success)
        assertTrue(response.error!!, response.error!!.contains("media endpoint"))
        assertTrue("the language part still ran", Modality.LANGUAGE in response.results)

        mediaUrl = mediaServer.baseUrl
        chatUrl = ChatCompletionsServer.deadUrl()
        val mediaOnly = orchestrator.checkAvailability()
        assertTrue(mediaOnly.imageGeneration)
        assertTrue(mediaOnly.speechProcessing)
        assertFalse(mediaOnly.languageProcessing)
    }

    @Test
    fun `results of modalities running concurrently are all kept`(): Unit = runBlocking {
        chatUrl = chatServer.baseUrl
        val orchestrator = orchestrator()
        orchestrator.initialize()
        repeat(20) {
            val response = orchestrator.processMultimodal(MultimodalRequest(textInput = "hi $it", quantumProcessing = true))
            assertTrue(Modality.LANGUAGE in response.results)
            // Quantum needs embeddings, which this server doesn't serve: its failure is reported, not lost
            assertTrue(Modality.QUANTUM in response.results || response.error?.contains("quantum") == true)
        }
    }
}
