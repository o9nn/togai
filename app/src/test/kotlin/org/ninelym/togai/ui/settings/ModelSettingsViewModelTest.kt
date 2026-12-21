package org.ninelym.togai.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.togai.ai.EndpointProbe
import org.ninelym.togai.ai.ModelSettings
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/** The settings screen saves, applies and really tests endpoints. */
@RunWith(RobolectricTestRunner::class)
class ModelSettingsViewModelTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = ChatCompletionsServer(models = listOf("my-model"), reply = { "OK from the server" })
    private val applied = mutableListOf<ModelSettings.Endpoints>()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        server.close()
    }

    private fun viewModel() = ModelSettingsViewModel(context) { applied += it }

    @Test
    fun `defaults are shown until something is saved`() {
        val form = viewModel().form.value
        assertEquals(ModelSettings.DEFAULT_BASE_URL, form.baseUrl)
        assertEquals(ModelSettings.DEFAULT_MODEL, form.model)
        assertEquals("", form.mediaBaseUrl)
    }

    @Test
    fun `save stores every endpoint and applies it live`() {
        val vm = viewModel()
        vm.edit {
            it.copy(
                baseUrl = server.baseUrl + "/", model = "my-model", apiKey = "secret",
                mediaBaseUrl = "http://10.0.0.2:8080/v1", mediaModel = "", mediaApiKey = "",
                visionBaseUrl = "https://vision.example/v1", visionModel = "llava", visionApiKey = "vkey"
            )
        }
        assertTrue(vm.save())

        val stored = ModelSettings.loadAll(context)
        assertEquals(server.baseUrl, stored.chat.baseUrl)
        assertEquals("my-model", stored.chat.model)
        assertEquals("secret", stored.chat.apiKey)
        assertEquals(ModelSettings.DEFAULT_MEDIA_MODEL, stored.media!!.model)
        assertNull("a blank media key means no key, not the chat key", stored.media!!.apiKey)
        assertEquals("llava", stored.vision!!.model)
        assertEquals("vkey", stored.vision!!.apiKey)
        assertEquals(listOf(stored), applied)

        // Removing the optional endpoints removes them from storage
        vm.edit { it.copy(mediaBaseUrl = "", visionBaseUrl = "") }
        assertTrue(vm.save())
        assertNull(ModelSettings.loadMedia(context))
        assertNull(ModelSettings.loadVision(context))
    }

    @Test
    fun `invalid settings are rejected and not saved`() {
        val vm = viewModel()
        vm.edit { it.copy(baseUrl = "not a url") }
        assertFalse(vm.save())
        assertTrue(vm.message.value!!.contains("Chat base URL"))
        assertTrue(applied.isEmpty())
        assertEquals(ModelSettings.DEFAULT_BASE_URL, ModelSettings.load(context).baseUrl)
    }

    @Test
    fun `test connection shows what the server actually answered`(): Unit = runBlocking {
        val vm = viewModel()
        vm.edit { it.copy(baseUrl = server.baseUrl, model = "my-model") }
        vm.test(EndpointRole.CHAT)
        val done = withTimeout(10_000) { vm.tests.first { it[EndpointRole.CHAT] is ConnectionTest.Done } }[EndpointRole.CHAT] as ConnectionTest.Done
        assertTrue(done.result.error ?: "", done.result.ok)
        assertEquals("OK from the server", done.result.reply)
        assertEquals(listOf("my-model"), done.result.servedModels)
        assertEquals(EndpointProbe.TEST_PROMPT, server.requests.last().messages.last().second)
    }

    @Test
    fun `test connection reports the real failure`(): Unit = runBlocking {
        val vm = viewModel()
        vm.edit { it.copy(baseUrl = server.baseUrl, model = "missing-model") }
        vm.test(EndpointRole.CHAT)
        val missing = withTimeout(10_000) { vm.tests.first { it[EndpointRole.CHAT] is ConnectionTest.Done } }[EndpointRole.CHAT] as ConnectionTest.Done
        assertTrue(missing.result.error!!, missing.result.error!!.contains("missing-model"))

        vm.edit { it.copy(baseUrl = ChatCompletionsServer.deadUrl()) }
        vm.test(EndpointRole.CHAT)
        val dead = withTimeout(20_000) {
            vm.tests.first { (it[EndpointRole.CHAT] as? ConnectionTest.Done)?.result?.reachable == false }
        }[EndpointRole.CHAT] as ConnectionTest.Done
        assertTrue(dead.result.error!!.isNotBlank())

        vm.test(EndpointRole.MEDIA)
        assertTrue(vm.tests.value[EndpointRole.MEDIA] is ConnectionTest.Invalid)
    }
}
