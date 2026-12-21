package org.ninelym.togai.ui.status

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.native.NativeLibraryLoader
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/** The status screen shows measured reachability and the loader's real library results. */
@RunWith(RobolectricTestRunner::class)
class StatusViewModelTest {

    private val chat = ChatCompletionsServer(models = listOf("chat-model"))
    private val media = ChatCompletionsServer(models = listOf("sd"))

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runCatching { NativeLibraryLoader.loadCoreLibraries() } // none exist on the JVM: all fail and are recorded
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        LanguageModels.configureOptional(null, null)
        chat.close()
        media.close()
    }

    private fun measured(vm: StatusViewModel) = runBlocking {
        withTimeout(20_000) { vm.state.first { it.measuredAt != null } }
    }

    @Test
    fun `endpoints are measured and libraries reported as the loader saw them`() {
        LanguageModels.configure(ModelEndpointConfig(chat.baseUrl, "chat-model"))
        LanguageModels.configureOptional(media = ModelEndpointConfig(media.baseUrl, "sd"), vision = null)
        val state = measured(StatusViewModel(memory = null))

        val (chatStatus, mediaStatus, visionStatus) = state.endpoints
        assertTrue(chatStatus.probe!!.reachable)
        assertEquals(true, chatStatus.probe!!.modelListed)
        assertEquals(media.baseUrl, mediaStatus.config!!.baseUrl)
        assertFalse(mediaStatus.sameAsChat)
        assertTrue(mediaStatus.probe!!.reachable)
        assertTrue("vision falls back to the chat endpoint", visionStatus.sameAsChat)
        assertEquals(NativeLibraryLoader.getFailedLibraries(), state.libraries.failed)
        assertTrue(state.libraries.failed.isNotEmpty())
    }

    @Test
    fun `an unreachable or wrong model is shown as such`() {
        LanguageModels.configure(ModelEndpointConfig(chat.baseUrl, "other-model"))
        LanguageModels.configureOptional(media = ModelEndpointConfig(ChatCompletionsServer.deadUrl(), "sd"), vision = null)
        val state = measured(StatusViewModel(memory = null))
        assertEquals(false, state.endpoints[0].probe!!.modelListed)
        assertFalse(state.endpoints[1].probe!!.reachable)
        assertTrue(state.endpoints[1].probe!!.error!!.isNotBlank())
    }
}
