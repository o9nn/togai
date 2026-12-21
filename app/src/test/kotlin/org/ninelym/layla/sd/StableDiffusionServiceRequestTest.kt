package org.ninelym.layla.sd

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.ai.ImageStyle
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.testing.MediaHttpServer
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The image request carries the user's sampler settings, cancelling aborts the HTTP request, and
 * the history survives in [ImageDatabase]. Runs against a real local HTTP server.
 */
@RunWith(RobolectricTestRunner::class)
class StableDiffusionServiceRequestTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = ImageDatabase.inMemory(context)
    private val dir: File = Files.createTempDirectory("sd").toFile()
    private val server = MediaHttpServer { _, _ -> Triple(200, "application/json", MediaHttpServer.IMAGE_RESPONSE) }

    @Before
    fun setUp() {
        LanguageModels.configureMedia(ModelEndpointConfig(server.baseUrl, "sd-test", timeoutSeconds = 30))
    }

    @After
    fun tearDown() {
        LanguageModels.configureOptional(null, null)
        server.close()
        db.close()
        dir.deleteRecursively()
    }

    @Test
    fun `negative prompt, steps, guidance and seed are sent to the server`(): Unit = runBlocking {
        val sd = StableDiffusionService(dir, db.historyDao())
        sd.initialize().getOrThrow()
        val image = sd.generateImage("a red fox", ImageStyle.DEFAULT, negativePrompt = "blurry, text", steps = 33, guidanceScale = 6.5f, seed = 4242L).getOrThrow()

        val body = Json.parseToJsonElement(String(server.requests.single().body)).jsonObject
        assertEquals("/v1/images/generations", server.requests.single().path)
        assertEquals("blurry, text", body["negative_prompt"]!!.jsonPrimitive.content)
        assertEquals(33, body["steps"]!!.jsonPrimitive.int)
        assertEquals(6.5f, body["cfg_scale"]!!.jsonPrimitive.float)
        assertEquals(6.5f, body["guidance_scale"]!!.jsonPrimitive.float)
        assertEquals(4242L, body["seed"]!!.jsonPrimitive.long)
        assertTrue(body["prompt"]!!.jsonPrimitive.content.startsWith("a red fox"))
        assertTrue(File(image.imagePath).readBytes().contentEquals(MediaHttpServer.PNG))
    }

    @Test
    fun `cancelling a task aborts the request and reports it`(): Unit = runBlocking {
        server.hold = CountDownLatch(1)
        val sd = StableDiffusionService(dir, db.historyDao())
        sd.initialize().getOrThrow()
        val pending = async(Dispatchers.Default) { sd.generateImage("a slow render") }
        assertTrue("request should reach the server", withContext(Dispatchers.IO) { server.requestStarted.await(10, TimeUnit.SECONDS) })
        val task = sd.activeTasks.value.single()
        sd.cancelTask(task.id).getOrThrow()
        val result = pending.await()
        assertTrue("cancelled generation must fail: $result", result.exceptionOrNull() is GenerationCancelledException)
        assertTrue(sd.activeTasks.value.isEmpty())
        assertTrue(sd.getHistory().isEmpty())
    }

    @Test
    fun `history is reloaded by a new service`(): Unit = runBlocking {
        val first = StableDiffusionService(dir, db.historyDao())
        first.initialize().getOrThrow()
        first.generateImage("a lighthouse", negativePrompt = "people", steps = 12, guidanceScale = 5f, seed = 7L).getOrThrow()

        val second = StableDiffusionService(dir, db.historyDao())
        second.initialize().getOrThrow()
        val record = second.getHistory().single()
        assertEquals("a lighthouse", record.image.prompt)
        assertEquals(GenerationParameters("a lighthouse", "people", 12, 5f, 7L), record.parameters)
        assertTrue(File(record.image.imagePath).isFile)

        second.clearHistory().getOrThrow()
        assertTrue(StableDiffusionService(dir, db.historyDao()).apply { initialize() }.getHistory().isEmpty())
    }
}
