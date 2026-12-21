package org.ninelym.layla.text

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.memory.ConceptEmbedder
import org.ninelym.layla.memory.MemoryDatabase
import org.ninelym.layla.memory.MemoryStore
import org.ninelym.layla.memory.inMemoryMemoryDatabase
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.ModelNotConfiguredException
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.llm.Role
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TextProcessingServiceTest {

    private lateinit var db: MemoryDatabase
    private lateinit var store: MemoryStore

    @Before
    fun setUp() {
        db = inMemoryMemoryDatabase()
        store = MemoryStore(db.memoryDao(), ConceptEmbedder())
    }

    @After
    fun tearDown() = db.close()

    /** Records the prompt it is given; its reply is not used as assistant text anywhere. */
    private class RecordingModel : LanguageModel {
        val prompts = mutableListOf<List<ChatMessage>>()
        override val modelId = "recording"
        override suspend fun chat(messages: List<ChatMessage>, options: GenerationOptions, onToken: ((String) -> Unit)?): Result<String> {
            prompts += messages
            onToken?.invoke("ok")
            return Result.success("ok")
        }
    }

    @Test
    fun `remember text stores it with its source app and auto tags`(): Unit = runBlocking {
        val service = TextProcessingService({ store })
        val saved = service.rememberText("Read https://example.org later", "com.android.chrome", "Chrome").getOrThrow()
        assertEquals("Chrome", saved.entry.sourceLabel)
        assertEquals("com.android.chrome", saved.entry.sourcePackage)
        assertEquals(listOf("url"), saved.entry.tags)
        assertEquals(saved.entry.id, store.all().single().id)
    }

    @Test
    fun `remember fails clearly when the store is unavailable`(): Unit = runBlocking {
        val service = TextProcessingService({ throw IllegalStateException("The memory store needs an Android Context") })
        val error = service.rememberText("x").exceptionOrNull()
        assertTrue(error?.message!!.contains("Android Context"))
    }

    @Test
    fun `asking without a configured model fails instead of answering`(): Unit = runBlocking {
        val service = TextProcessingService({ store }, modelProvider = { Result.failure(ModelNotConfiguredException()) })
        assertTrue(service.askAboutText("Some text").exceptionOrNull() is ModelNotConfiguredException)
    }

    @Test
    fun `asking about text sends the selection, source, question and relevant memories to the model`(): Unit = runBlocking {
        store.remember("My dog is allergic to chicken", sourceLabel = "Notes")
        store.remember("Spaghetti night is Thursday")
        val model = RecordingModel()
        val service = TextProcessingService({ store }, modelProvider = { Result.success(model) })
        val streamed = StringBuilder()

        val reply = service.askAboutText("New puppy food formula with chicken", "Is this OK for my dog?", "Chrome") { streamed.append(it) }

        assertEquals("ok", reply.getOrThrow())
        assertEquals("ok", streamed.toString())
        val prompt = model.prompts.single()
        assertEquals(Role.SYSTEM, prompt.first().role)
        assertTrue(prompt.any { it.role == Role.SYSTEM && it.content.contains("allergic to chicken") })
        assertFalse(prompt.any { it.content.contains("Spaghetti night") })
        val user = prompt.last()
        assertEquals(Role.USER, user.role)
        assertTrue(user.content.contains("New puppy food formula with chicken"))
        assertTrue(user.content.contains("(from Chrome)"))
        assertTrue(user.content.endsWith("Is this OK for my dog?"))
    }

    @Test
    fun `default question and truncation`() {
        val long = "a".repeat(TextProcessingService.MAX_TEXT_CHARS + 10)
        val message = TextProcessingService.buildUserMessage(long, TextProcessingService.DEFAULT_QUESTION, null)
        assertTrue(message.contains("cut to its first"))
        assertFalse(message.contains("a".repeat(TextProcessingService.MAX_TEXT_CHARS + 1)))
        assertEquals(listOf("email", "long-form"),
            TextProcessingService.autoTags("mail me at a@b.co " + "word ".repeat(60)))
    }

    @Test
    fun `live model answers about selected text`(): Unit = runBlocking {
        val config = ModelEndpointConfig.fromEnvironment()
        assumeTrue("no live model configured (TOGAI_LLM_BASE_URL/TOGAI_LLM_MODEL)", config != null)
        val service = TextProcessingService({ store }, modelProvider = { Result.success(OpenAICompatibleModel(config!!)) })
        val reply = service.askAboutText("Machine learning is a subset of artificial intelligence.", "In one sentence, what is this about?")
        assertTrue(reply.getOrThrow().isNotBlank())
    }
}
