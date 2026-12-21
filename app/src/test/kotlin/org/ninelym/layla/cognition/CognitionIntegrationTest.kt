package org.ninelym.layla.cognition

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.ninelym.layla.LaylaAssistant
import org.ninelym.layla.chat.ChatDatabase
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.layla.taskmgr.AppTaskKinds
import org.ninelym.layla.taskmgr.DurableTaskRegistry
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/**
 * The engine is fed by a real chat exchange (the model served over HTTP) and its state persists
 * through the service container.
 */
@RunWith(RobolectricTestRunner::class)
class CognitionIntegrationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = ChatCompletionsServer(reply = { "Kyoto's Fushimi Inari shrine has thousands of torii gates." })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closeables = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        scope.cancel()
        closeables.forEach { runCatching(it) }
        server.close()
    }

    private suspend fun <T> eventually(block: suspend () -> T?): T = withTimeout(20_000) {
        var value = block()
        while (value == null) { delay(50); value = block() }
        value
    }

    @Test
    fun `a chat exchange with the model becomes atoms and links in the running engine`(): Unit = runBlocking {
        val db = ChatDatabase.inMemory(context).also { closeables += { it.close() } }
        val inference = LaylaInferenceService({ Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) })
        val chat = ChatService(inference, db.chatDao()).also { closeables += { it.shutdown() } }
        chat.awaitLoaded()
        val cognition = CognitionService(folder.root.resolve("engine.json"), attentionIntervalMs = 100, saveIntervalMs = 200)
        cognition.start(scope, chat.conversations, null)

        val id = chat.createConversation("Japan")
        chat.sendMessage(id, "Tell me about shrines in Kyoto").getOrThrow()
        val reply = chat.getConversation(id)!!.messages.last()
        assertEquals(MessageRole.ASSISTANT, reply.role)

        val replyAtom = eventually { cognition.searchAtoms("msg:${reply.id}").singleOrNull() }
        assertEquals("assistant: Kyoto's Fushimi Inari shrine has thousands of torii gates.", replyAtom.name)
        val links = cognition.linksOf(replyAtom.id)
        assertTrue(links.any { it.label == "answers" })
        assertTrue(links.any { it.label == "mentions" && it.others.single().id == "concept:kyoto" })
        // Kyoto came up in the question and in the answer
        assertTrue(cognition.searchAtoms("concept:kyoto").single().sti > 0.5f)

        // The background loops run the attention cycle and save the changed state
        eventually { cognition.status.value.cyclesRun.takeIf { it > 0 } }
        eventually { cognition.status.value.savedAt }
        assertTrue(cognition.stateFile.isFile)

        // Deleting the conversation removes its atoms
        chat.deleteConversation(id)
        eventually { cognition.searchAtoms("msg:").takeIf { it.isEmpty() } }
        cognition.stop()
    }

    @Test
    fun `engine state persists through the service container`(): Unit = runBlocking {
        val dataDir = folder.newFolder("data")
        fun container() = LaylaAssistant(context, dataDir, folder.newFolder()).also { layla ->
            closeables += { layla.chatDatabase?.close(); layla.analyticsDatabase?.close() }
        }
        val first = container()
        assertEquals(dataDir.resolve("cognition/engine.json"), first.cognition.stateFile)
        first.cognition.syncConversations(listOf(Conversation("c", "Plants", 1L, messages = listOf(
            Message("u", "c", MessageRole.USER, "How often should I water basil?", 1L),
            Message("a", "c", MessageRole.ASSISTANT, "Water basil when the topsoil feels dry.", 2L)
        ))))
        first.cognition.runAttentionCycle()
        val before = first.cognition.searchAtoms("")
        first.cognition.save().getOrThrow()

        val second = container()
        assertTrue(second.cognition.restore().getOrThrow())
        assertEquals(before, second.cognition.searchAtoms(""))
        assertEquals(first.cognition.statistics().links, second.cognition.statistics().links)

        // The container registers the background-task handlers, including saving the engine
        assertNotNull(DurableTaskRegistry.handler(AppTaskKinds.SAVE_ENGINE))
        assertTrue(second.appTasks.run(AppTaskKinds.SAVE_ENGINE, emptyMap()).success)
    }
}
