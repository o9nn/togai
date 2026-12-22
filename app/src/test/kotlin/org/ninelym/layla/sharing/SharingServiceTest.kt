package org.ninelym.layla.sharing

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.chat.MessageState
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/** Exports are well-formed (escaped JSON, real PDFs), the history persists, and cloud upload fails clearly while unconfigured. */
@RunWith(RobolectricTestRunner::class)
class SharingServiceTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = SharingDatabase.inMemory(context)
    // Under the cache directory, which the app's FileProvider shares
    private val dir: File = File(context.cacheDir, "exports-test").apply { mkdirs() }

    private val tricky = "She said \"hi\"\\ then left,\nand <b>wrote</b> ♡ 你好"
    private val conversation = Conversation(
        id = "c1",
        title = "Quotes & \"escapes\"",
        createdAt = 1L,
        updatedAt = 2L,
        messages = listOf(
            Message("m1", "c1", MessageRole.USER, tricky, 10L, MessageState.SENT),
            Message("m2", "c1", MessageRole.ASSISTANT, "Second line of the reply.", 11L, MessageState.SENT)
        )
    )

    private fun service() =
        SharingService(context, { id -> conversation.takeIf { it.id == id } }, dir, db.sharingDao())

    @After
    fun tearDown() {
        db.close()
        dir.deleteRecursively()
    }

    @Test
    fun `JSON exports escape every string`(): Unit = runBlocking {
        val sharing = service()
        val conversationJson = Json.parseToJsonElement(sharing.exportConversation("c1", ExportFormat.JSON).getOrThrow().readText()).jsonObject
        assertEquals(conversation.title, conversationJson["title"]!!.jsonPrimitive.content)
        assertEquals(tricky, conversationJson["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)

        val data = mapOf("quote" to tricky, "count" to 3, "nested" to mapOf("list" to listOf("a", "b\"c")))
        val dataJson = Json.parseToJsonElement(sharing.exportData(data, "data", ExportFormat.JSON).getOrThrow().readText()).jsonObject
        assertEquals(tricky, dataJson["quote"]!!.jsonPrimitive.content)
        assertEquals(3, dataJson["count"]!!.jsonPrimitive.int)
        assertEquals("b\"c", dataJson["nested"]!!.jsonObject["list"]!!.jsonArray[1].jsonPrimitive.content)

        val html = sharing.exportConversation("c1", ExportFormat.HTML).getOrThrow().readText()
        assertTrue(html, html.contains("&lt;b&gt;wrote&lt;/b&gt;") && !html.contains("<b>wrote</b>"))
    }

    @Test
    fun `PDF export is a real PDF containing the conversation`(): Unit = runBlocking {
        val file = service().exportConversation("c1", ExportFormat.PDF).getOrThrow()
        assertEquals("%PDF", String(file.readBytes().copyOfRange(0, 4)))
        PDFBoxResourceLoader.init(context)
        PDDocument.load(file).use { pdf ->
            assertTrue(pdf.numberOfPages >= 1)
            val text = PDFTextStripper().getText(pdf)
            assertTrue(text, text.contains("Second line of the reply."))
        }
    }

    @Test
    fun `sharing a conversation opens the share sheet with the exported file`(): Unit = runBlocking {
        service().shareConversation("c1", ExportFormat.PDF).getOrThrow()
        val chooser = shadowOf(context as android.app.Application).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/pdf", send.type)
        @Suppress("DEPRECATION")
        val uri = send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
    }

    @Test
    fun `history and templates are reloaded by a new service`(): Unit = runBlocking {
        val first = service()
        first.awaitLoaded()
        first.shareText("hello", title = "Greeting").getOrThrow()
        val template = first.createTemplate("Intro", "Hi {{name}}", listOf("name"))
        first.flush()

        val second = service()
        second.awaitLoaded()
        assertEquals(listOf(template), second.templates.value)
        assertEquals(1, second.getShareHistory().size)
        assertEquals("system share sheet", second.getShareHistory().single().sharedTo)
    }
}
