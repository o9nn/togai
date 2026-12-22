package org.ninelym.layla

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [LaylaAssistant.shutdown] must keep what was written just before it and must not hang. */
@RunWith(RobolectricTestRunner::class)
class LaylaAssistantShutdownTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test(timeout = 60_000)
    fun `changes made right before shutdown are kept`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val data = folder.newFolder("data")
        val cache = folder.newFolder("cache")

        val first = LaylaAssistant(context, data, cache)
        first.chatService.awaitLoaded()
        val ids = (1..20).map { first.chatService.createConversation(title = "Chat $it") }
        // No flush: shutdown itself has to drain the queued writes before closing the database
        first.shutdown()

        val second = LaylaAssistant(context, data, cache)
        second.chatService.awaitLoaded()
        assertEquals(ids.toSet(), ids.filter { it in second.chatService.conversations.value }.toSet())
        second.shutdown()
    }
}
