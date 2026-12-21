package org.ninelym.togai.ai

import android.content.Context
import android.net.Uri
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
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.layla.inference.ModelState
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.LlamaCppModel
import org.ninelym.llm.OnDeviceModel
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.togai.ui.settings.ModelSettingsViewModel
import org.ninelym.togai.ui.settings.OnDeviceTest
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Choosing an on-device GGUF model: import through a document URI, selection, persistence,
 * application to [LanguageModels], and the clear failure when the llama.cpp library is not
 * packaged (as on the host JVM, where no Android native library exists).
 */
@RunWith(RobolectricTestRunner::class)
class OnDeviceModelSettingsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val applied = mutableListOf<ModelSettings.Endpoints>()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        ModelSettings.importedModels(context).forEach { ModelSettings.deleteModel(context, it) }
        ModelSettings.selectEndpoint(context)
        ModelSettings.apply(context)
    }

    /** A file that starts like a GGUF model (it is not a loadable one). */
    private fun ggufDocument(name: String, size: Int = 4096): Uri {
        val f = File(context.cacheDir, name)
        f.writeBytes("GGUF".toByteArray() + ByteArray(size - 4) { (it % 251).toByte() })
        return Uri.fromFile(f)
    }

    @Test
    fun `import copies a GGUF document into the models directory`() {
        val progress = mutableListOf<Long>()
        val file = ModelSettings.importModel(context, ggufDocument("tiny model.gguf", 3_000_000)) { done, _ -> progress += done }
        assertEquals(File(ModelSettings.modelsDir(context), "tiny_model.gguf"), file)
        assertEquals(3_000_000L, file.length())
        assertEquals(3_000_000L, progress.last())
        assertEquals(listOf(file), ModelSettings.importedModels(context))
        assertFalse(File(ModelSettings.modelsDir(context), "tiny_model.gguf.part").exists())
    }

    @Test
    fun `a file that is not GGUF is rejected and nothing is kept`() {
        val notGguf = File(context.cacheDir, "notes.gguf").apply { writeText("just text") }
        val error = runCatching { ModelSettings.importModel(context, Uri.fromFile(notGguf)) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException && error.message!!.contains("not a GGUF"))
        assertTrue(ModelSettings.importedModels(context).isEmpty())
    }

    @Test
    fun `selecting an imported model makes it the chat model and keeps the HTTP endpoint`() {
        val file = ModelSettings.importModel(context, ggufDocument("chat.gguf"))
        assertNull(ModelSettings.loadOnDevice(context))
        ModelSettings.selectOnDevice(context, file, 2048)
        assertEquals(ModelSettings.OnDeviceChoice(file, 2048), ModelSettings.loadOnDevice(context))

        ModelSettings.apply(context)
        val chat = LanguageModels.current().getOrThrow()
        assertTrue(chat is OnDeviceModel && chat.file == file && chat.contextSize == 2048)
        assertEquals("chat.gguf", chat.modelId)
        // Embeddings/speech/images still go to the configured server
        assertEquals(ModelSettings.load(context).baseUrl, LanguageModels.currentEndpoint().getOrThrow().config.baseUrl)

        ModelSettings.selectEndpoint(context)
        ModelSettings.apply(context)
        assertTrue(LanguageModels.current().getOrThrow() is OpenAICompatibleModel)
        assertEquals("the imported model stays selectable", "chat.gguf", ModelSettings.selectedModelName(context))
    }

    @Test
    fun `deleting the active model switches chat back to the endpoint`() {
        val file = ModelSettings.importModel(context, ggufDocument("gone.gguf"))
        ModelSettings.selectOnDevice(context, file)
        ModelSettings.deleteModel(context, file)
        assertFalse(file.exists())
        assertNull(ModelSettings.loadOnDevice(context))
    }

    @Test
    fun `without the native library on-device requests fail naming it`(): Unit = runBlocking {
        val file = ModelSettings.importModel(context, ggufDocument("model.gguf"))
        val error = LlamaCppModel.load(file).exceptionOrNull()
        assertTrue(error.toString(), error is IllegalStateException && error.message!!.contains("libllama-jni.so"))

        val reply = OnDeviceModel(file).chat(listOf(ChatMessage.user("Hi")))
        assertTrue(reply.exceptionOrNull()!!.message!!.contains("libllama-jni.so"))

        // The inference service accepts a local GGUF path and reports the real reason it can't run it
        val service = LaylaInferenceService()
        val loaded = service.loadModel(file.absolutePath)
        assertTrue(loaded.exceptionOrNull()!!.message!!.contains("libllama-jni.so"))
        assertTrue(service.modelState.value is ModelState.Error)
    }

    @Test
    fun `settings screen imports, selects and really tests the on-device model`(): Unit = runBlocking {
        val vm = ModelSettingsViewModel(context) { applied += it }
        vm.importModel(ggufDocument("phone.gguf"))
        val state = withTimeout(10_000) { vm.onDevice.first { it.importing == null && it.models.isNotEmpty() } }
        assertEquals("phone.gguf", state.models.single().name)
        assertEquals(4096L, state.models.single().sizeBytes)
        assertEquals("phone.gguf", state.selected)
        assertTrue(state.active)
        assertEquals(1, applied.size)

        vm.testOnDevice("phone.gguf")
        val done = withTimeout(10_000) { vm.onDeviceTest.first { it is OnDeviceTest.Done } } as OnDeviceTest.Done
        assertNull(done.reply)
        assertTrue(done.error!!, done.error!!.contains("libllama-jni.so"))

        vm.useEndpoint()
        assertFalse(vm.onDevice.value.active)
        assertEquals(2, applied.size)
    }
}
