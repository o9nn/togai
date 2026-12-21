package org.ninelym.layla.document

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * PDF text comes from the text layer (PDFBox), the vision model is only needed for pages without
 * one, and the library survives in [DocumentDatabase].
 */
@RunWith(RobolectricTestRunner::class)
class DocumentProcessingServiceTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = DocumentDatabase.inMemory(context)
    private val dir: File = Files.createTempDirectory("docs").toFile()
    private val server = ChatCompletionsServer()
    private val model = { Result.success<org.ninelym.llm.LanguageModel>(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) }
    private var visionCalls = 0
    private val noVision: () -> Result<OpenAICompatibleModel> = {
        visionCalls++
        Result.failure(IllegalStateException("no vision model configured"))
    }

    private fun service(vision: () -> Result<OpenAICompatibleModel> = noVision) =
        DocumentProcessingService(context, db.documentDao(), File(dir, "store"), model, vision)

    @After
    fun tearDown() {
        db.close()
        server.close()
        dir.deleteRecursively()
    }

    /** Writes a PDF whose pages have the given text; a null entry is a page with no text layer. */
    private fun pdf(name: String, vararg pages: String?): File {
        PDFBoxResourceLoader.init(context)
        val file = File(dir, name)
        PDDocument().use { doc ->
            pages.forEach { text ->
                val page = PDPage()
                doc.addPage(page)
                if (text != null) PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 12f)
                    cs.newLineAtOffset(72f, 700f)
                    cs.showText(text)
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    @Test
    fun `PDF text is read from the text layer without the vision model`(): Unit = runBlocking {
        val file = pdf("report.pdf", "Quarterly revenue grew by twelve percent.", "Costs fell in the second half.")
        val docs = service()
        val document = docs.loadDocument(file.absolutePath).getOrThrow()
        assertEquals(2, document.pageCount)

        val text = docs.extractText(document.id).getOrThrow()
        assertTrue(text, text.contains("Quarterly revenue grew by twelve percent."))
        assertTrue(text, text.contains("Costs fell in the second half."))
        assertEquals("the vision model must not be asked for pages with text", 0, visionCalls)
        assertTrue(docs.getDocument(document.id)!!.visionPages.isEmpty())
    }

    @Test
    fun `a page without a text layer needs the vision model and says which page`(): Unit = runBlocking {
        val file = pdf("scan.pdf", "Cover page text.", null)
        val docs = service()
        val document = docs.loadDocument(file.absolutePath).getOrThrow()
        val result = docs.extractText(document.id)
        assertTrue("extraction must fail without a vision model", result.isFailure)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message, message.contains("Page(s) 2") && message.contains("no vision model configured"))
        assertEquals(1, visionCalls)
    }

    @Test
    fun `questions are answered by the model from the PDF's text`(): Unit = runBlocking {
        server.reply = { "The capital is Paris." }
        val file = pdf("facts.pdf", "France is a country in Europe. Its capital is Paris.")
        val docs = service()
        val document = docs.loadDocument(file.absolutePath).getOrThrow()
        val answer = docs.askQuestion(document.id, "What is the capital of France?").getOrThrow()
        assertEquals("The capital is Paris.", answer.answer)
        val prompt = server.requests.last().messages.last().second
        assertTrue(prompt, prompt.contains("Its capital is Paris."))
    }

    @Test
    fun `library, text and annotations are reloaded by a new service`(): Unit = runBlocking {
        val file = pdf("notes.pdf", "Meeting notes: ship on Friday.")
        val first = service()
        first.awaitLoaded()
        val document = first.loadDocument(file.absolutePath).getOrThrow()
        first.extractText(document.id).getOrThrow()
        val note = Annotation(page = 1, text = "Check date", type = AnnotationType.NOTE, position = AnnotationPosition(0.1f, 0.2f, 0.3f, 0.05f))
        first.addAnnotation(document.id, note).getOrThrow()

        val second = service()
        second.awaitLoaded()
        val reloaded = second.getDocument(document.id)!!
        assertEquals(1, reloaded.pageCount)
        assertTrue(reloaded.extractedText!!.contains("ship on Friday"))
        assertEquals(listOf(note), reloaded.annotations)

        second.deleteDocument(document.id).getOrThrow()
        val third = service()
        third.awaitLoaded()
        assertTrue(third.documents.value.none { it.id == document.id })
    }

    @Test
    fun `importing a picked file copies it into app storage`(): Unit = runBlocking {
        val source = File(dir, "picked.txt").apply { writeText("Plain text from the picker.") }
        val docs = service()
        val document = docs.importDocument(Uri.fromFile(source)).getOrThrow()
        assertEquals("picked.txt", document.fileName)
        assertEquals("text/plain", document.mimeType)
        assertEquals(null, document.pageCount)
        assertTrue(File(document.filePath).parentFile!!.path.endsWith("store"))
        assertEquals("Plain text from the picker.", docs.extractText(document.id).getOrThrow())
    }

    @Test
    fun `the AID document endpoint reads PDFs through the document service`(): Unit = runBlocking {
        val file = pdf("aid.pdf", "Quarterly revenue grew by twelve percent.")
        val withService = org.ninelym.aid.endpoint.DocumentEndpoint(model, documentService = service())
        withService.initialize()
        val loaded = withService.handle(
            org.ninelym.aid.hub.EndpointRequest(action = "load", payload = null, parameters = mapOf("path" to file.path)),
            org.ninelym.aid.core.AIDTensor()
        )
        assertTrue("$loaded", loaded is org.ninelym.aid.core.AIDResult.Success)
        val data = (loaded as org.ninelym.aid.core.AIDResult.Success).data as Map<*, *>
        assertEquals(6, data["wordCount"])
        assertEquals(0, visionCalls)

        val withoutService = org.ninelym.aid.endpoint.DocumentEndpoint(model)
        withoutService.initialize()
        val refused = withoutService.handle(
            org.ninelym.aid.hub.EndpointRequest(action = "load", payload = null, parameters = mapOf("path" to file.path)),
            org.ninelym.aid.core.AIDTensor()
        )
        assertTrue("$refused", refused is org.ninelym.aid.core.AIDResult.Error &&
            refused.message.contains("document service"))
    }
}
