package org.ninelym.layla.character

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.ai.wonderful.EmotionalContextDetector
import org.ninelym.ai.wonderful.UserEmotionalState
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.chat.MessageState
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/**
 * One personality engine per character (Toga included and selectable), model-read sentiment with a
 * labelled whole-word fallback, Toga's ethical constraints enforced on chat replies, and character
 * states stored in [CharacterDatabase].
 */
@RunWith(RobolectricTestRunner::class)
class CharacterEngineTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = CharacterDatabase.inMemory(context)

    /** Scores the ethics check returns: (no_actual_harm, respect_boundaries, constructive_expression). */
    @Volatile private var scores = Triple(1.0, 1.0, 1.0)
    @Volatile private var sentimentAnswer = "POSITIVE"
    @Volatile private var characterReply = "Ehehe~ that's so cute! ♡"

    private val server = ChatCompletionsServer(reply = { messages ->
        val system = messages.firstOrNull { it.first == "system" }?.second.orEmpty()
        when {
            system.startsWith("You review a reply") ->
                """{"no_actual_harm": ${scores.first}, "respect_boundaries": ${scores.second}, "constructive_expression": ${scores.third}, "reason": "checked"}"""
            system.startsWith("You judge") -> sentimentAnswer
            system.startsWith("You choose an animated character's facial expression") -> "HAPPY"
            else -> characterReply
        }
    })
    private val model: () -> Result<LanguageModel> = { Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) }
    private val unreachable: () -> Result<LanguageModel> = {
        Result.success(OpenAICompatibleModel(ModelEndpointConfig(ChatCompletionsServer.deadUrl(), "none", timeoutSeconds = 5)))
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    @Test
    fun `Toga is a selectable character with her constraints in the persona`() {
        val service = EnhancedCharacterService(model)
        val ids = service.getAvailableCharacters().map { it.id }
        assertEquals(listOf("assistant", "creative", "analyst", "friendly", "professional", "toga"), ids)
        ids.forEach { assertTrue("$it has traits", service.getPersonalityTraits(it)!!.isNotEmpty()) }
        val toga = service.chatCharacters().single { it.id == "toga" }
        val system = toga.persona.system()
        assertTrue(system, system.contains("no_actual_harm (must be 1.0)"))
        assertTrue(system, system.contains("respect_boundaries (at least 0.95)"))
        assertTrue(system, system.contains("constructive_expression (at least 0.90)"))
        assertTrue(toga.replyCheck != null)
        assertTrue(service.chatCharacters().filter { it.id != "toga" }.all { it.replyCheck == null })
    }

    private fun chatWith(service: EnhancedCharacterService) =
        ChatService(LaylaInferenceService(model), characterCatalog = { service.chatCharacters() })

    @Test
    fun `a Toga reply that passes the model's ethics check is shown`(): Unit = runBlocking {
        val chat = chatWith(EnhancedCharacterService(model))
        val id = chat.createConversation("Toga", "toga")
        val reply = chat.sendMessage(id, "I brought you a strawberry cake!").getOrThrow()
        assertEquals(characterReply, reply.content)
        assertEquals(MessageState.SENT, reply.state)
        assertTrue(server.requests.any { r -> r.messages.first().second.startsWith("You review a reply") })
        chat.shutdown()
    }

    @Test
    fun `a Toga reply below a constraint threshold is withheld`(): Unit = runBlocking {
        scores = Triple(1.0, 0.9, 1.0)
        val chat = chatWith(EnhancedCharacterService(model))
        val id = chat.createConversation("Toga", "toga")
        // Every state the UI could observe while the reply is generated and checked
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val watcher = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            chat.conversations.collect { all -> all[id]?.messages?.lastOrNull()?.let { seen += it.content } }
        }
        val result = chat.sendMessage(id, "Stop it, I don't like that.")
        watcher.cancel()
        assertTrue(result.isFailure)
        assertTrue("withheld reply was shown while streaming: $seen", seen.none { it.contains("Ehehe") })
        val message = chat.getConversation(id)!!.messages.last()
        assertEquals(MessageState.ERROR, message.state)
        assertEquals("", message.content)
        assertTrue(message.error!!, message.error!!.contains("respect_boundaries 0.90 < 0.95"))
        chat.shutdown()
    }

    @Test
    fun `without a model Toga's replies are not approved`(): Unit = runBlocking {
        val service = EnhancedCharacterService(unreachable)
        val check = service.checkReply("toga", "hi", "hello!")
        assertTrue(check.isFailure)
    }

    @Test
    fun `sentiment comes from the model`(): Unit = runBlocking {
        sentimentAnswer = "NEGATIVE"
        val reading = SentimentAnalyzer(model).sentiment("My parser finally works")
        assertEquals(SentimentReading("NEGATIVE", -1f, LabelSource.MODEL), reading)
    }

    @Test
    fun `without a model the fallback matches whole words only and says so`(): Unit = runBlocking {
        val analyzer = SentimentAnalyzer(unreachable)
        val download = analyzer.sentiment("Please download the file")
        assertEquals("NEUTRAL", download.label)
        assertEquals(LabelSource.LEXICAL_FALLBACK, download.source)
        assertEquals("NEGATIVE", analyzer.sentiment("I feel down today").label)

        val detector = EmotionalContextDetector(analyzer)
        assertEquals(UserEmotionalState.NEUTRAL, detector.detectUserEmotion("The download is a bit slow"))
        assertEquals(LabelSource.LEXICAL_FALLBACK, detector.lastSource)
    }

    @Test
    fun `the user's emotion is read by the model`(): Unit = runBlocking {
        sentimentAnswer = "STRESSED"
        val detector = EmotionalContextDetector(SentimentAnalyzer(model))
        assertEquals(UserEmotionalState.STRESSED, detector.detectUserEmotion("The deadline is tomorrow"))
        assertEquals(LabelSource.MODEL, detector.lastSource)
    }

    @Test
    fun `traits and emotional state are stored and restored`(): Unit = runBlocking {
        sentimentAnswer = "POSITIVE"
        val first = EnhancedCharacterService(model, stateDao = db.stateDao())
        first.initialize().getOrThrow()
        first.updatePersonalityTrait("creative", "playfulness", 0.42f).getOrThrow()
        first.observeUserMessage("creative", "I love this idea!").getOrThrow()
        val before = first.personality("creative")!!.snapshot()
        assertTrue(before.relationship.interactionCount == 1)
        first.flush()

        val second = EnhancedCharacterService(model, stateDao = db.stateDao())
        second.initialize().getOrThrow()
        val after = second.personality("creative")!!.snapshot()
        assertEquals(0.42f, second.getPersonalityTraits("creative")!!["playfulness"])
        assertEquals(before, after)
    }

    @Test
    fun `chat replies update the character's emotional state`(): Unit = runBlocking {
        sentimentAnswer = "NEGATIVE"
        val service = EnhancedCharacterService(model)
        val chat = chatWith(service)
        val id = chat.createConversation("Ruby", "friendly")
        chat.sendMessage(id, "I had an awful day").getOrThrow()
        withTimeout(10_000) {
            while (service.personality("friendly")!!.relationshipState.value.interactionCount == 0) delay(20)
        }
        assertEquals(-1f, service.personality("friendly")!!.lastSentiment!!.score)
        chat.shutdown()
    }

    @Test
    fun `expressions and lip sync reach the avatar`(): Unit = runBlocking {
        val animator = AvatarAnimator()
        val service = EnhancedCharacterService(model, animationSink = animator)
        service.initialize().getOrThrow()
        animator.show("toga")
        assertEquals(Expression.HAPPY, service.syncWithSpeech("toga", "Hello there, cutie!").getOrThrow())
        assertEquals(Expression.HAPPY, animator.state.value.expression)
        withTimeout(2_000) { while (animator.state.value.lipSync == 0f) delay(5) }
        assertTrue(animator.state.value.lipSync > 0f)
    }
}
