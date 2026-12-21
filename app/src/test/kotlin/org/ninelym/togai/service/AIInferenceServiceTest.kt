package org.ninelym.togai.service

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.chat.MessageState
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The generation service is in the foreground exactly while a chat reply is being generated, and
 * the reply continues without any screen.
 */
@RunWith(RobolectricTestRunner::class)
class AIInferenceServiceTest {

    /** A model whose reply is held back until [release] completes, to observe generation in progress. */
    private class HeldModel : LanguageModel {
        val release = CompletableDeferred<String>()
        override val modelId = "held"
        override suspend fun chat(messages: List<ChatMessage>, options: GenerationOptions, onToken: ((String) -> Unit)?): Result<String> {
            val text = release.await()
            onToken?.invoke(text)
            return Result.success(text)
        }
    }

    @Test
    fun `runs in the foreground while a reply is generated and stops afterwards`(): Unit = runBlocking {
        val model = HeldModel()
        val chat = ChatService(LaylaInferenceService({ Result.success(model) }))
        val conversation = chat.createConversation("Long story")
        assertTrue(chat.submitMessage(conversation, "Tell me a long story"))

        val controller = Robolectric.buildService(AIInferenceService::class.java, Intent())
        controller.get().chatServiceOverride = chat
        val service = controller.create().startCommand(0, 1).get()
        shadowOf(Looper.getMainLooper()).idle()

        val shadow = shadowOf(service)
        val notification = shadow.lastForegroundNotification
        assertNotNull("the service must be in the foreground", notification)
        assertEquals(AIInferenceService.NOTIFICATION_ID, shadow.lastForegroundNotificationId)
        assertTrue(notification.extras.getString("android.text")!!.contains("Long story"))
        assertFalse(shadow.isStoppedBySelf)

        model.release.complete("Once upon a time.")
        while (chat.generating.value.isNotEmpty()) Thread.sleep(10)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("the service stops once no reply is being generated", shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        val reply = chat.getConversation(conversation)!!.messages.last()
        assertEquals(MessageState.SENT, reply.state)
        assertEquals("Once upon a time.", reply.content)
        chat.shutdown()
    }

    @Test
    fun `start asks Android to start the foreground service`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        AIInferenceService.start(app)
        val started = shadowOf(app).nextStartedService
        assertEquals(AIInferenceService::class.java.name, started.component!!.className)
    }
}
