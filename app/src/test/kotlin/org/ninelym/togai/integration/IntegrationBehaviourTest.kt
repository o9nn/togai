package org.ninelym.togai.integration

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.jni.LlamaCppJni
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelNotConfiguredException
import org.ninelym.togai.ui.integrations.DeviceIntegrationState
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

private class FixedModel(private val reply: String) : LanguageModel {
    override val modelId = "fixed"
    override suspend fun chat(messages: List<ChatMessage>, options: GenerationOptions, onToken: ((String) -> Unit)?) =
        Result.success(reply)
}

@RunWith(RobolectricTestRunner::class)
class OrchestratorConfirmationTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun termux(): TermuxIntegrationService = mockk<TermuxIntegrationService>().also {
        coEvery { it.executeCommand(any(), any(), any(), any()) } returns TermuxIntegrationService.CommandResult(0, "done", "")
    }

    @Test
    fun `model-proposed command runs only after the user approves it`(): Unit = runBlocking {
        val t = termux()
        val orchestrator = TogaiPlusOrchestrator(app, { Result.success(FixedModel("ls -la ~/Documents")) }, t)
        val seen = mutableListOf<String>()

        val declined = orchestrator.execute("list my documents") { command, _ -> seen += command; false }
        assertTrue(declined.startsWith("Cancelled"))
        coVerify(exactly = 0) { t.executeCommand(any(), any(), any(), any()) }

        val approved = orchestrator.execute("list my documents") { _, _ -> true }
        assertTrue(approved.contains("done"))
        assertEquals(listOf("ls -la ~/Documents"), seen)
        coVerify(exactly = 1) { t.executeCommand("ls -la ~/Documents", any(), any(), any()) }
    }

    @Test
    fun `blacklisted commands are refused even when approved`(): Unit = runBlocking {
        val t = termux()
        listOf("rm -rf /", "rm -rf ~", "mkfs.ext4 /dev/sda", "dd if=/dev/zero of=/dev/sda", ":(){ :|:& };:").forEach { cmd ->
            val orchestrator = TogaiPlusOrchestrator(app, { Result.success(FixedModel(cmd)) }, t)
            assertTrue(cmd, orchestrator.execute("x") { _, _ -> true }.startsWith("Refusing"))
        }
        coVerify(exactly = 0) { t.executeCommand(any(), any(), any(), any()) }
    }

    @Test
    fun `without a model the request fails loudly`(): Unit = runBlocking {
        val orchestrator = TogaiPlusOrchestrator(app, { Result.failure(ModelNotConfiguredException()) }, termux())
        assertTrue(runCatching { orchestrator.execute("x") { _, _ -> true } }.exceptionOrNull() is IntegrationModelException)
        val step = orchestrator.executeWorkflow(listOf(TogaiPlusOrchestrator.WorkflowStep("a", "LLM", "ask", mapOf("prompt" to "hi"))))
        assertFalse(step.success)
    }

    @Test
    fun `file steps quote the path`(): Unit = runBlocking {
        val t = termux()
        val orchestrator = TogaiPlusOrchestrator(app, { Result.success(FixedModel("x")) }, t)
        orchestrator.executeWorkflow(listOf(TogaiPlusOrchestrator.WorkflowStep("r", "FILE", "read", mapOf("path" to "a'; rm -rf ~; '"))))
        coVerify { t.executeCommand("cat 'a'\\''; rm -rf ~; '\\'''", any(), any(), any()) }
    }
}

class UsagePredictorTest {

    @Test
    fun `ranks by usage, recency and time of day and names the main reason`() {
        val now = 10L * 24 * 3_600_000
        val ranked = UsagePredictor.rank(
            listOf(
                UsagePredictor.AppUsage("heavy", foregroundMs = 5 * 3_600_000, lastUsed = now - 48 * 3_600_000, launchesAtThisHour = 0),
                UsagePredictor.AppUsage("habit", foregroundMs = 600_000, lastUsed = now - 30 * 3_600_000, launchesAtThisHour = 9),
                UsagePredictor.AppUsage("recent", foregroundMs = 60_000, lastUsed = now - 60_000, launchesAtThisHour = 0),
                UsagePredictor.AppUsage("unused", foregroundMs = 0, lastUsed = 0, launchesAtThisHour = 0)
            ),
            now, limit = 5
        )
        assertEquals(listOf("heavy", "habit", "recent"), ranked.map { it.first.packageName })
        assertEquals(SystemIntelligenceService.PredictionReason.FREQUENT_USE, ranked[0].third)
        assertEquals(SystemIntelligenceService.PredictionReason.TIME_PATTERN, ranked[1].third)
        assertEquals(SystemIntelligenceService.PredictionReason.RECENT_USE, ranked[2].third)
        assertTrue(ranked.all { it.second in 0f..1f })
    }
}

@RunWith(RobolectricTestRunner::class)
class ScreenContextTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `screen context is offered only when the service runs and the user enabled it`() {
        SystemIntelligenceService.setScreenContextInChatEnabled(app, true)
        assertNull("no accessibility service running", screenContextForPrompt())
        assertTrue(SystemIntelligenceService.isScreenContextInChatEnabled(app))
        SystemIntelligenceService.setScreenContextInChatEnabled(app, false)
        assertFalse(SystemIntelligenceService.isScreenContextInChatEnabled(app))
    }

    @Test
    fun `prompt block names the app and carries the visible text`() {
        val content = SystemIntelligenceService.ScreenContent(
            packageName = "com.example.mail", activityName = null, windowTitle = "Inbox",
            textContent = listOf(
                SystemIntelligenceService.TextElement("Meeting moved to 3pm", null, null),
                SystemIntelligenceService.TextElement("Meeting moved to 3pm", null, null),
                SystemIntelligenceService.TextElement("From: Dana", null, null)
            ),
            interactiveElements = emptyList()
        )
        val block = SystemIntelligenceService.formatForPrompt(content, "Mail")!!
        assertTrue(block.startsWith("The user's screen (app: Mail, window: Inbox) shows:"))
        assertEquals(1, Regex("Meeting moved").findAll(block).count())
        assertTrue(block.contains("From: Dana"))
        assertNull(SystemIntelligenceService.formatForPrompt(content.copy(textContent = emptyList()), "Mail"))
    }

    @Test
    fun `device integration state reflects real grants`() {
        var state = DeviceIntegrationState.read(app)
        assertFalse(state.accessibilityEnabled)
        assertFalse(state.notificationAccess)
        assertFalse(state.termuxInstalled)
        assertFalse(state.termuxPermission)

        shadowOf(app).grantPermissions(TermuxIntegrationService.RUN_COMMAND_PERMISSION)
        android.provider.Settings.Secure.putString(
            app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${app.packageName}/${SystemIntelligenceService::class.java.name}"
        )
        state = DeviceIntegrationState.read(app)
        assertTrue(state.termuxPermission)
        assertTrue(state.accessibilityEnabled)
    }

    @Test
    fun `Now Playing without notification access fails with an explanation`() {
        val result = MediaSessionReader.currentMedia(app)
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("Notification access"))
    }
}

@RunWith(RobolectricTestRunner::class)
class LlamaCppGuardTest {

    @Test
    fun `native calls fail with a clear error when llama-jni is not packaged`() {
        val error = runCatching { LlamaCppJni.systemInfo() }.exceptionOrNull()
        assertTrue(error.toString(), error is IllegalStateException)
        assertTrue(error!!.message!!.contains("llama-jni"))
        assertFalse(LlamaCppJni.isLoaded())
        val gguf = java.io.File.createTempFile("model", ".gguf").apply { deleteOnExit() }
        val load = runBlocking { org.ninelym.llm.LlamaCppModel.load(gguf) }
        assertTrue(load.exceptionOrNull() is IllegalStateException)
    }
}

class AskModelTest {
    @Test
    fun `askModel returns the model's text or throws`(): Unit = runBlocking {
        assertEquals("hi", askModel("q", provider = { Result.success(FixedModel("hi")) }))
        assertTrue(runCatching { askModel("q", provider = { Result.failure(ModelNotConfiguredException()) }) }
            .exceptionOrNull() is IntegrationModelException)
    }
}
