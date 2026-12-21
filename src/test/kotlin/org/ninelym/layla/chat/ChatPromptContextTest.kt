package org.ninelym.layla.chat

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer

/**
 * Context about the user's message (saved memories in the app) reaches the model in the system
 * prompt, and a failing lookup doesn't stop the reply.
 */
class ChatPromptContextTest {

    private val server = ChatCompletionsServer()
    private val inference = LaylaInferenceService({ Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) })
    private val seen = mutableListOf<String>()

    @After
    fun tearDown() = server.close()

    private fun systemPrompt() = server.requests.last().messages.single { it.first == "system" }.second

    @Test
    fun `context for the message is appended to the system prompt`(): Unit = runBlocking {
        val chat = ChatService(inference, promptContext = { msg -> seen += msg; "Relevant memories:\n- likes green tea" })
        try {
            val id = chat.createConversation("A")
            chat.sendMessage(id, "what should I drink?").getOrThrow()
            assertEquals(listOf("what should I drink?"), seen)
            assertTrue(systemPrompt().endsWith("Relevant memories:\n- likes green tea"))
        } finally {
            chat.shutdown()
        }
    }

    @Test
    fun `failing or empty context leaves the persona prompt unchanged`(): Unit = runBlocking {
        val plain = ChatService(inference)
        val failing = ChatService(inference, promptContext = { throw IllegalStateException("store down") })
        try {
            plain.sendMessage(plain.createConversation("P"), "hi").getOrThrow()
            val expected = systemPrompt()
            failing.sendMessage(failing.createConversation("F"), "hi").getOrThrow()
            assertEquals(expected, systemPrompt())
        } finally {
            plain.shutdown()
            failing.shutdown()
        }
    }
}
