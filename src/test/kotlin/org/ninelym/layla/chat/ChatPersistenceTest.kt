package org.ninelym.layla.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/** Conversations and messages survive in [ChatDatabase] and are loaded by a new [ChatService]. */
@RunWith(RobolectricTestRunner::class)
class ChatPersistenceTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = ChatDatabase.inMemory(context)
    private val server = ChatCompletionsServer()
    private val inference = LaylaInferenceService({ Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) })
    private val services = mutableListOf<ChatService>()

    private fun newService() = ChatService(inference, db.chatDao()).also { services += it }

    @After
    fun tearDown() {
        services.forEach { it.shutdown() }
        db.close()
        server.close()
    }

    @Test
    fun `conversations and messages are reloaded by a new service`(): Unit = runBlocking {
        val first = newService()
        first.awaitLoaded()
        val id = first.createConversation("Trip plans", characterId = ChatCharacter.DEFAULT_ID)
        first.sendMessage(id, "Where should I go?").getOrThrow()
        assertTrue(first.renameConversation(id, "Holiday"))
        first.flush()

        val second = newService()
        second.awaitLoaded()
        val loaded = second.getConversation(id)!!
        assertEquals("Holiday", loaded.title)
        assertEquals(first.getConversation(id)!!.messages, loaded.messages)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), loaded.messages.map { it.role })

        // The reloaded conversation is the context of the next reply
        second.sendMessage(id, "And when?").getOrThrow()
        assertEquals(
            listOf("Where should I go?", loaded.messages[1].content, "And when?"),
            server.requests.last().messages.drop(1).map { it.second }
        )
    }

    @Test
    fun `deletions are persisted`(): Unit = runBlocking {
        val service = newService()
        service.awaitLoaded()
        val keep = service.createConversation("keep")
        val drop = service.createConversation("drop")
        service.sendMessage(keep, "one").getOrThrow()
        service.sendMessage(drop, "two").getOrThrow()
        val userMessage = service.getConversation(keep)!!.messages.first()
        service.deleteMessage(keep, userMessage.id)
        service.deleteConversation(drop)
        service.flush()

        assertEquals(1, db.chatDao().messages(keep).size)
        assertTrue(db.chatDao().messages(drop).isEmpty())
        val reloaded = newService().also { it.awaitLoaded() }
        assertNull(reloaded.getConversation(drop))
        assertEquals(listOf(MessageRole.ASSISTANT), reloaded.getConversation(keep)!!.messages.map { it.role })

        reloaded.clearConversation(keep)
        reloaded.flush()
        assertTrue(db.chatDao().messages(keep).isEmpty())
    }

    @Test
    fun `a reply interrupted by the app stopping is marked as failed on load`(): Unit = runBlocking {
        val dao = db.chatDao()
        dao.upsertConversation(ConversationEntity("c1", "Interrupted", ChatCharacter.DEFAULT_ID, 1L, 2L))
        dao.upsertMessage(MessageEntity("m1", "c1", "USER", "hi", 1L, "SENT", null, null))
        dao.upsertMessage(MessageEntity("m2", "c1", "ASSISTANT", "Hel", 2L, "GENERATING", null, null))

        val service = newService()
        service.awaitLoaded()
        val reply = service.getConversation("c1")!!.messages.last()
        assertEquals(MessageState.ERROR, reply.state)
        assertTrue(reply.error!!.contains("Interrupted"))
        assertEquals("ERROR", dao.messages("c1").last().state)
    }
}
