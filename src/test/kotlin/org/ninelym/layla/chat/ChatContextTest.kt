package org.ninelym.layla.chat

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.layla.character.CharacterInfo
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer

/**
 * Each conversation is its own model context: requests are checked as the model server received
 * them over HTTP.
 */
class ChatContextTest {

    private val server = ChatCompletionsServer()
    private val inference = LaylaInferenceService({ Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) })
    private val aria = ChatCharacter.from(CharacterInfo("creative", "Aria", "Creative Companion"), mapOf("creativity" to 0.9f))
    private val chat = ChatService(inference, characterCatalog = { listOf(ChatCharacter.LAYLA, aria) })

    @After
    fun tearDown() {
        chat.shutdown()
        server.close()
    }

    private fun lastRequestTurns() = server.requests.last().messages.filter { it.first != "system" }

    @Test
    fun `conversations do not share context`(): Unit = runBlocking {
        val a = chat.createConversation("A")
        val b = chat.createConversation("B")
        chat.sendMessage(a, "alpha one").getOrThrow()
        chat.sendMessage(b, "bravo one").getOrThrow()
        assertEquals(listOf("user" to "bravo one"), lastRequestTurns())

        chat.sendMessage(a, "alpha two").getOrThrow()
        val turns = lastRequestTurns()
        assertEquals(listOf("user", "assistant", "user"), turns.map { it.first })
        assertEquals(listOf("alpha one", "reply 2", "alpha two"), turns.map { it.second })
        assertTrue("conversation B leaked into A: $turns", turns.none { "bravo" in it.second })
    }

    @Test
    fun `deleted and cleared messages are no longer context`(): Unit = runBlocking {
        val id = chat.createConversation("A")
        chat.sendMessage(id, "secret word is mango").getOrThrow()
        val first = chat.getConversation(id)!!.messages.first()
        assertTrue(chat.deleteMessage(id, first.id))
        chat.sendMessage(id, "what was it?").getOrThrow()
        assertTrue(lastRequestTurns().none { "mango" in it.second })

        assertTrue(chat.clearConversation(id))
        chat.sendMessage(id, "fresh start").getOrThrow()
        assertEquals(listOf("user" to "fresh start"), lastRequestTurns())
    }

    @Test
    fun `reply streams into the conversation and is the model's text`(): Unit = runBlocking {
        server.reply = { "streamed answer in several words" }
        val id = chat.createConversation()
        val reply = chat.sendMessage(id, "hello").getOrThrow()
        assertTrue(server.requests.last().stream)
        assertEquals("streamed answer in several words", reply.content)
        val stored = chat.getConversation(id)!!.messages
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), stored.map { it.role })
        assertEquals(MessageState.SENT, stored.last().state)
        assertEquals(reply.content, stored.last().content)
    }

    @Test
    fun `a model failure stays in the conversation as an error and is not context`(): Unit = runBlocking {
        val id = chat.createConversation()
        server.failWith = 500
        assertTrue(chat.sendMessage(id, "first").isFailure)
        val failed = chat.getConversation(id)!!.messages.last()
        assertEquals(MessageState.ERROR, failed.state)
        assertTrue("error should carry the server's answer: ${failed.error}", failed.error!!.contains("500"))

        server.failWith = null
        chat.sendMessage(id, "second").getOrThrow()
        // The failed reply is not sent back to the model as something it said
        assertEquals(listOf("user", "user"), lastRequestTurns().map { it.first })
    }

    @Test
    fun `the conversation's character sets the system prompt`(): Unit = runBlocking {
        val id = chat.createConversation("With Aria", characterId = "creative")
        chat.sendMessage(id, "hi").getOrThrow()
        val system = server.requests.last().messages.first()
        assertEquals("system", system.first)
        assertTrue(system.second, system.second.startsWith("You are Aria."))
        assertTrue(system.second, "creativity" in system.second)

        assertTrue(chat.setConversationCharacter(id, ChatCharacter.DEFAULT_ID))
        chat.sendMessage(id, "hi again").getOrThrow()
        assertEquals(LaylaInferenceService.LAYLA.system(), server.requests.last().messages.first().second)
        assertFalse(chat.setConversationCharacter(id, "nobody"))
    }

    @Test
    fun `submitted messages are generated in the background and tracked`(): Unit = runBlocking {
        val id = chat.createConversation()
        assertTrue(chat.submitMessage(id, "hello"))
        assertTrue(id in chat.generating.value)
        assertFalse("a second reply in the same conversation must wait", chat.submitMessage(id, "again"))
        kotlinx.coroutines.withTimeout(10_000) { chat.generating.first { it.isEmpty() } }
        assertEquals(MessageState.SENT, chat.getConversation(id)!!.messages.last().state)
    }

    @Test
    fun `rename keeps a trimmed title and rejects blanks`() {
        val id = chat.createConversation("Old")
        assertTrue(chat.renameConversation(id, "  New title "))
        assertEquals("New title", chat.getConversation(id)!!.title)
        assertFalse(chat.renameConversation(id, "  "))
        assertFalse(chat.renameConversation("missing", "x"))
    }
}

