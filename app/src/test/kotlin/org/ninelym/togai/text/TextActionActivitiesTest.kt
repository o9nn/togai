package org.ninelym.togai.text

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.memory.MemoryEntry
import org.ninelym.togai.TogaiApplication
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Launches the real text-action activities with the intents the text selection toolbar and the
 * share sheet send, against the app's real memory store (Room) and model configuration. No model
 * server runs here, so embeddings and answers are unavailable: memories must still be saved (with
 * keyword search) and "Chat with text" must report the model error, not invent an answer.
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(application = TogaiApplication::class)
class TextActionActivitiesTest {

    private val app: TogaiApplication get() = ApplicationProvider.getApplicationContext()

    private fun installApp(pkg: String, label: String) {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; nonLocalizedLabel = label }
        })
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private fun memories(): List<MemoryEntry> = runBlocking { app.layla.memoryStore.all() }

    private fun processText(text: String) = Intent(Intent.ACTION_PROCESS_TEXT)
        .setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, text as CharSequence)
        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)

    @Test
    fun `selection toolbar - remember saves the text with the calling app`() {
        installApp("com.example.reader", "Reader")
        val controller = Robolectric.buildActivity(RememberTextActivity::class.java, processText("Gate code is 4471"))
        shadowOf(controller.get()).setCallingPackage("com.example.reader")
        val activity = controller.setup().get()

        waitUntil("save") { activity.state.value is RememberUiState.Saved }
        val saved = (activity.state.value as RememberUiState.Saved)
        assertEquals("Gate code is 4471", saved.entry.content)
        assertEquals("com.example.reader", saved.entry.sourcePackage)
        assertEquals("Reader", saved.entry.sourceLabel)
        // Without a reachable embedding endpoint it is saved anyway, and the reason is shown
        if (saved.entry.embeddingModel == null) assertTrue(saved.embeddingError != null)
        assertTrue(memories().any { it.id == saved.entry.id && it.sourceLabel == "Reader" })
        // The selected text in the calling app is left alone
        assertEquals(android.app.Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
    }

    @Test
    fun `share sheet - remember saves shared text with the referrer app`() {
        installApp("com.example.notes", "Notes")
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Passport expires in March 2027")
            .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://com.example.notes"))
        val activity = Robolectric.buildActivity(RememberTextActivity::class.java, intent).setup().get()

        waitUntil("save") { activity.state.value is RememberUiState.Saved }
        val entry = memories().single { it.content == "Passport expires in March 2027" }
        assertEquals("Notes", entry.sourceLabel)
        assertEquals("com.example.notes", entry.sourcePackage)
        // Found again by search (keyword ranking, as no embeddings are available)
        val found = runBlocking { app.layla.memoryStore.search("passport") }
        assertEquals(entry.id, found.hits.first().entry.id)
    }

    @Test
    fun `remember without text reports it and saves nothing`() {
        val before = memories().size
        val activity = Robolectric.buildActivity(RememberTextActivity::class.java,
            Intent(Intent.ACTION_SEND).setType("text/plain")).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.state.value is RememberUiState.Failed)
        assertEquals(before, memories().size)
    }

    @Test
    fun `chat with text asks the configured model and reports its failure instead of answering`() {
        val served = runBlocking { org.ninelym.llm.LanguageModels.currentEndpoint().getOrNull()?.listModels()?.isSuccess == true }
        org.junit.Assume.assumeFalse("a model server is reachable; this test covers the unreachable case", served)
        installApp("com.example.reader", "Reader")
        val controller = Robolectric.buildActivity(ChatWithTextActivity::class.java, processText("E = mc^2"))
        shadowOf(controller.get()).setCallingPackage("com.example.reader")
        val activity = controller.setup().get()
        assertEquals("E = mc^2", activity.state.value.text)
        assertEquals("Reader", activity.state.value.source?.label)

        waitUntil("model call to finish") { !activity.state.value.asking }
        val state = activity.state.value
        assertEquals("", state.answer)
        assertTrue(state.error, state.error!!.startsWith("The model could not answer"))

        // The selected text can still be remembered from this window
        activity.remember(answer = false)
        waitUntil("save") { activity.state.value.saveMessage != null }
        assertTrue(memories().any { it.content == "E = mc^2" && it.sourcePackage == "com.example.reader" })
    }

    @Test
    fun `chat with shared text without any text shows an error and does not call the model`() {
        val activity = Robolectric.buildActivity(ChatWithTextActivity::class.java,
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "  ")).setup().get()
        assertNull(activity.state.value.text)
        assertTrue(!activity.state.value.asking && activity.state.value.error != null)
    }

    @Test
    fun `manifest offers both actions in the text selection toolbar and the share sheet`() {
        for (action in listOf(Intent.ACTION_PROCESS_TEXT, Intent.ACTION_SEND)) {
            val handlers = app.packageManager.queryIntentActivities(Intent(action).setType("text/plain"), 0)
                .map { it.activityInfo.name }
            assertTrue("$action -> $handlers", RememberTextActivity::class.java.name in handlers)
            assertTrue("$action -> $handlers", ChatWithTextActivity::class.java.name in handlers)
        }
    }
}
