package org.ninelym.nativehost

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.ninelym.jni.LlamaCppJni
import org.ninelym.jni.LlamaCppJni.FinishReason
import org.ninelym.jni.LlamaCppJni.SamplingParams
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LlamaCppModel
import java.util.Collections

/**
 * Runs the real llama.cpp JNI bridge (host build of libllama-jni.so, same sources and llama.cpp
 * release as the APK) on a real GGUF model: tinyllamas stories260K. Skipped when the host library
 * has not been built (`gradle :app:buildHostNative`) or the model cannot be downloaded.
 */
class LlamaCppHostTest {

    companion object {
        private var model: LlamaCppModel? = null

        @JvmStatic
        @BeforeClass
        fun loadModel() {
            val lib = HostNative.requireLibrary(LlamaCppJni.LIBRARY)
            val gguf = HostNative.requireTestModel()
            LlamaCppJni.loadFrom(lib)
            model = runBlocking { LlamaCppModel.load(gguf, contextSize = 256, threads = 2).getOrThrow() }
        }

        @JvmStatic
        @AfterClass
        fun freeModel() {
            model?.close()
        }
    }

    private val m: LlamaCppModel get() = model!!

    private fun completeFresh(prompt: String, params: SamplingParams, stop: List<String> = emptyList()): String = runBlocking {
        m.clearCache()
        m.complete(prompt, params, stop).getOrThrow()
    }

    @Test
    fun `model metadata comes from the GGUF`() {
        val info = m.info
        assertEquals(512, info.vocabularySize)
        assertEquals(256, info.contextSize)
        assertTrue(info.description, info.description.contains("llama", ignoreCase = true))
        assertTrue(info.parameterCount in 100_000L..1_000_000L)
        assertEquals("llama", info.metadata["gguf.general.architecture"])
        assertNull("stories260K has no chat template", info.chatTemplate)
        assertTrue(LlamaCppJni.version().contains("b13368"))
    }

    @Test
    fun `tokenizer round-trips text`() {
        val tokens = m.tokenize("Once upon a time", addSpecial = false)
        assertTrue(tokens.isNotEmpty())
        assertTrue(tokens.all { it in 0 until 512 })
        assertEquals("Once upon a time", LlamaCppJni.detokenize(m.handle, tokens).trim())
    }

    @Test
    fun `chat template is applied by llama cpp`() {
        val messages = listOf(ChatMessage.system("Be brief."), ChatMessage.user("Hi"))
        // The GGUF has no template, so the ChatML fallback is used
        assertEquals("chatml", m.chatTemplate)
        assertEquals(
            "<|im_start|>system\nBe brief.<|im_end|>\n<|im_start|>user\nHi<|im_end|>\n<|im_start|>assistant\n",
            m.formatPrompt(messages)
        )
        // Another built-in template through the raw bridge
        val llama2 = LlamaCppJni.applyChatTemplate(m.handle, listOf("user" to "Hi"), true, "llama2")
        assertTrue(llama2, llama2.contains("[INST]") && llama2.contains("Hi"))
        // Without a template in the GGUF and none given, llama.cpp's refusal is reported
        val error = runCatching { LlamaCppJni.applyChatTemplate(m.handle, listOf("user" to "Hi")) }.exceptionOrNull()
        assertTrue(error is IllegalStateException && error.message!!.contains("chat template"))
    }

    @Test
    fun `generation with a fixed seed is deterministic and streamed`() {
        val params = SamplingParams(temperature = 0.8f, topK = 40, topP = 0.95f, seed = 1234, maxTokens = 40)
        val streamed = StringBuilder()
        val first = runBlocking {
            m.clearCache()
            m.complete("Once upon a time", params) { streamed.append(it) }.getOrThrow()
        }
        val stats = m.lastStats!!
        println("stories260K, seed 1234: Once upon a time$first")
        assertTrue("generated: '$first'", first.isNotBlank())
        // A real language model continues with words, not arbitrary bytes
        assertTrue("generated: '$first'", first.count { it.isLetter() || it == ' ' } > first.length * 3 / 4)
        assertEquals(first, streamed.toString())
        assertTrue(stats.generatedTokens in 1..40)
        assertTrue(stats.promptTokens > 1)

        val second = completeFresh("Once upon a time", params)
        assertEquals(first, second)

        val otherSeed = completeFresh("Once upon a time", params.copy(seed = 99))
        val greedy1 = completeFresh("Once upon a time", params.copy(temperature = 0f))
        val greedy2 = completeFresh("Once upon a time", params.copy(temperature = 0f, seed = 7))
        assertEquals("greedy decoding ignores the seed", greedy1, greedy2)
        // Sampling really depends on the seed (with 40 tokens, two seeds giving equal text is not plausible)
        assertNotEquals(first, otherSeed)
    }

    @Test
    fun `cached prefix is reused for a follow-up prompt`() = runBlocking {
        val params = SamplingParams(temperature = 0f, maxTokens = 8)
        m.clearCache()
        m.complete("Once upon a time there was a", params).getOrThrow()
        assertEquals(0, m.lastStats!!.reusedTokens)
        m.complete("Once upon a time there was a little", params).getOrThrow()
        assertTrue(m.lastStats!!.reusedTokens > 3)
    }

    @Test
    fun `stop sequence ends generation and is not returned`() {
        val params = SamplingParams(temperature = 0f, maxTokens = 60)
        val full = completeFresh("Once upon a time", params)
        assertTrue("need some text to cut: '$full'", full.length > 20)
        val stop = full.substring(12, 16)
        val cut = completeFresh("Once upon a time", params, stop = listOf(stop))
        assertEquals(full.substring(0, full.indexOf(stop)), cut)
        assertEquals(FinishReason.STOPPED_BY_CALLBACK, m.lastStats!!.finishReason)
    }

    @Test
    fun `chat through the LanguageModel interface returns model text`() = runBlocking {
        m.clearCache()
        val pieces = Collections.synchronizedList(mutableListOf<String>())
        val reply = m.chat(
            listOf(ChatMessage.user("Tell me a story.")),
            GenerationOptions(temperature = 0.7f, maxTokens = 24, seed = 5L)
        ) { pieces += it }.getOrThrow()
        assertTrue(reply.isNotBlank())
        assertEquals(reply, pieces.joinToString(""))
    }

    @Test
    fun `cancel stops a running generation`() = runBlocking {
        m.clearCache()
        var tokens = 0
        val text = m.complete("Once upon a time", SamplingParams(temperature = 0.8f, seed = 1, maxTokens = 200)) {
            tokens++
            if (tokens == 3) m.cancel()
        }.getOrThrow()
        val stats = m.lastStats!!
        assertEquals(FinishReason.CANCELLED, stats.finishReason)
        assertTrue("stopped after ${stats.generatedTokens} tokens", stats.generatedTokens in 3..4)
        assertTrue(text.isNotEmpty())
    }

    @Test
    fun `cancelling the coroutine stops native generation`() = runBlocking {
        m.clearCache()
        val firstToken = CompletableDeferred<Unit>()
        var tokens = 0
        val job = launch(Dispatchers.Default) {
            m.complete("Once upon a time", SamplingParams(temperature = 0.8f, seed = 1, maxTokens = 200)) {
                tokens++
                firstToken.complete(Unit)
                Thread.sleep(20) // 200 tokens would take 4 s
            }
        }
        firstToken.await()
        val started = System.nanoTime()
        job.cancel()
        withTimeout(2_000) { job.join() }
        assertTrue("generation went on for $tokens tokens", tokens < 20)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
        // The session is usable afterwards
        assertTrue(completeFresh("Once", SamplingParams(temperature = 0f, maxTokens = 5)).isNotEmpty())
    }

    @Test
    fun `a missing model file is reported`() = runBlocking {
        val error = LlamaCppModel.load(java.io.File("build/test-models/does-not-exist.gguf")).exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        val garbage = java.io.File.createTempFile("not-a-model", ".gguf").apply { writeText("hello"); deleteOnExit() }
        val loadError = LlamaCppModel.load(garbage).exceptionOrNull()
        assertTrue(loadError?.message, loadError is IllegalArgumentException && loadError.message!!.contains("could not load"))
    }
}
