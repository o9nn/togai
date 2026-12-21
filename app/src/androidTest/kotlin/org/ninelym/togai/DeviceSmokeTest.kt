package org.ninelym.togai

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.neural.GgmlNeuralSymbolicKernel
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.LlamaCppModel
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.native.NativeLibraryLoader
import org.ninelym.togai.integration.TermuxIntegrationService
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Runs on a device or emulator against the installed app: native libraries, on-device llama.cpp,
 * the ggml kernel, chat through a served model, memories, Termux commands and the launched UI.
 *
 * Instrumentation arguments (each test that needs one is skipped without it):
 * - `llmBaseUrl`, `llmModel`: an OpenAI-compatible server the device can reach
 *   (on the emulator, a server on the host is http://10.0.2.2:PORT/v1)
 * - `gguf`: a GGUF file name under the app's files/models directory
 *
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.llmBaseUrl=http://10.0.2.2:8080/v1 \
 *   -Pandroid.testInstrumentationRunnerArguments.llmModel=qwen2.5-0.5b-instruct \
 *   -Pandroid.testInstrumentationRunnerArguments.gguf=stories260K.gguf
 * ```
 */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val args = InstrumentationRegistry.getArguments()
    private val app get() = compose.activity.application as TogaiApplication

    @Test
    fun appStartsAndItsNativeLibrariesLoad() {
        // The launched activity shows the chat list
        compose.waitUntil(LONG_WAIT_MS) { compose.onAllNodes(hasText("Chats")).fetchSemanticsNodes().isNotEmpty() }
        listOf("c++_shared", "ggml-base", "ggml", "ggml-neural-symbolic").forEach {
            assertTrue("lib$it.so not loaded: ${NativeLibraryLoader.getFailedLibraries()}", NativeLibraryLoader.isLibraryLoaded(it))
        }
    }

    @Test
    fun ggmlKernelComputesOnTheDevice() {
        val kernel = GgmlNeuralSymbolicKernel()
        assertTrue("kernel failed to initialise", kernel.initialize())
        try {
            val input = CognitiveTensor(0.1f, 0.2f, 0.3f, 0.4f, 0.5f)
            val identity = FloatArray(25) { if (it % 6 == 0) 1f else 0f }
            val out = kernel.tensorInference(input, identity)
            // forward = tanh(W x) with W = I
            assertEquals(kotlin.math.tanh(0.3f), out.context, 1e-4f)
        } finally {
            kernel.shutdown()
        }
    }

    @Test
    fun onDeviceLlamaCppGeneratesText(): Unit = runBlocking {
        val name = args.getString("gguf")
        assumeTrue("no gguf argument", name != null)
        val file = File(app.filesDir, "models/$name")
        assumeTrue("$file not on the device", file.isFile)
        val model = LlamaCppModel.load(file, contextSize = 256, threads = 2).getOrThrow()
        try {
            val text = model.chat(
                listOf(ChatMessage.user("Once upon a time")),
                GenerationOptions(maxTokens = 24, temperature = 0f)
            ).getOrThrow()
            assertTrue("empty generation", text.isNotBlank())
            android.util.Log.i("DeviceSmokeTest", "on-device llama.cpp: $text")
        } finally {
            model.close()
        }
    }

    @Test
    fun chatReplyComesFromTheServedModel(): Unit = runBlocking {
        val url = args.getString("llmBaseUrl")
        assumeTrue("no llmBaseUrl argument", url != null)
        LanguageModels.configure(ModelEndpointConfig(url!!, args.getString("llmModel") ?: "model", timeoutSeconds = 900))
        val chat = app.layla.chatService
        val id = chat.createConversation("Device test")
        val reply = chat.sendMessage(id, "Reply with one short friendly sentence.").getOrThrow()
        assertTrue("empty reply", reply.content.isNotBlank())
        android.util.Log.i("DeviceSmokeTest", "served model reply: ${reply.content}")
        chat.deleteConversation(id)
    }

    @Test
    fun memoriesAreStoredAndFound(): Unit = runBlocking {
        val store = app.layla.memoryStore
        val saved = store.remember("The device test parked the car on level 4", sourceLabel = "DeviceSmokeTest").getOrThrow()
        val found = store.search("where is the car parked").hits
        assertTrue("memory not found: $found", found.any { it.entry.content.contains("level 4") })
        store.delete(saved.entry.id)
    }

    @Test
    fun termuxRunsACommandAndReportsItsOutput(): Unit = runBlocking {
        // Needs Termux installed, allow-external-apps=true in ~/.termux/termux.properties,
        // and "Run commands in Termux environment" granted to Togai
        val termux = TermuxIntegrationService.getInstance(app)
        assumeTrue("Termux not set up", termux.checkTermuxStatus().isFullyAvailable)
        val marker = "togai-${System.nanoTime()}"
        val result = termux.executeCommand("echo $marker; echo oops >&2; exit 3", timeout = 120.seconds)
        assertEquals(result.toSummary(), 3, result.exitCode)
        assertEquals(marker, result.stdout.trim())
        assertEquals("oops", result.stderr.trim())
    }

    private companion object {
        /** Software-emulated devices draw a frame in tens of seconds. */
        const val LONG_WAIT_MS = 600_000L
    }
}
