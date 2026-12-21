package org.ninelym.togai.integration

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Parsing of the result bundle Termux's RunCommandService sends back. */
@RunWith(RobolectricTestRunner::class)
class TermuxResultParserTest {

    private fun bundle(vararg pairs: Pair<String, Any>) = Bundle().apply {
        pairs.forEach { (k, v) ->
            when (v) {
                is String -> putString(k, v)
                is Int -> putInt(k, v)
            }
        }
    }

    @Test
    fun `successful command yields its output and exit code`() {
        val r = TermuxResultParser.parse(bundle("stdout" to "hello\n", "stderr" to "", "exitCode" to 0, "err" to -1), 42)
        assertEquals(0, r.exitCode)
        assertEquals("hello", r.stdout)
        assertEquals(42, r.executionTimeMs)
        assertTrue(r.isSuccess)
        assertFalse(r.truncated)
    }

    @Test
    fun `non-zero exit code and stderr are kept`() {
        val r = TermuxResultParser.parse(bundle("stdout" to "", "stderr" to "ls: nope: No such file", "exitCode" to 2, "err" to -1))
        assertEquals(2, r.exitCode)
        assertEquals("ls: nope: No such file", r.stderr)
        assertFalse(r.isSuccess)
    }

    @Test
    fun `allow-external-apps refusal tells the user how to enable it`() {
        val r = TermuxResultParser.parse(bundle(
            "err" to 2,
            "errmsg" to "RunCommandService requires `allow-external-apps` property to be set to `true` in `~/.termux/termux.properties` file."
        ))
        assertEquals(TermuxIntegrationService.RESULT_EXTERNAL_APPS_DISABLED, r.exitCode)
        assertTrue(r.stderr, r.stderr.contains("allow-external-apps=true"))
        assertTrue(r.stderr.contains("termux.properties"))
    }

    @Test
    fun `other Termux errors carry the error message`() {
        val r = TermuxResultParser.parse(bundle("err" to 150, "errmsg" to "Executable not found"))
        assertEquals(TermuxIntegrationService.RESULT_EXECUTION_ERROR, r.exitCode)
        assertTrue(r.stderr.contains("Executable not found"))
    }

    @Test
    fun `truncated output is flagged`() {
        val r = TermuxResultParser.parse(bundle("stdout" to "abc", "stdout_original_length" to "100000", "exitCode" to 0, "err" to -1))
        assertTrue(r.truncated)
    }

    @Test
    fun `missing bundle or exit code is an error, not success`() {
        assertEquals(TermuxIntegrationService.RESULT_EXECUTION_ERROR, TermuxResultParser.parse(null).exitCode)
        assertEquals(TermuxIntegrationService.RESULT_EXECUTION_ERROR, TermuxResultParser.parse(bundle("stdout" to "x", "err" to -1)).exitCode)
    }
}

/**
 * The RUN_COMMAND round trip: the intent sent to Termux, and the result delivered through the
 * PendingIntent to [TermuxResultReceiver].
 */
@RunWith(RobolectricTestRunner::class)
class TermuxExecutionTest {

    private lateinit var app: Application
    private lateinit var termux: TermuxIntegrationService

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        termux = TermuxIntegrationService(app)
    }

    private fun installTermux() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = TermuxIntegrationService.TERMUX_PACKAGE; versionName = "0.118.0" })
    }

    @Test
    fun `without Termux the command fails clearly`() = runBlocking {
        val r = termux.executeCommand("true")
        assertEquals(TermuxIntegrationService.RESULT_TERMUX_NOT_INSTALLED, r.exitCode)
    }

    @Test
    fun `without the runtime permission the command is not sent`() = runBlocking {
        installTermux()
        val r = termux.executeCommand("true")
        assertEquals(TermuxIntegrationService.RESULT_PERMISSION_DENIED, r.exitCode)
        assertTrue(r.stderr.contains("Device integrations"))
        assertEquals(null, shadowOf(app).nextStartedService)
    }

    @Test
    fun `command is sent to RunCommandService and its result comes back through the PendingIntent`() = runBlocking {
        installTermux()
        shadowOf(app).grantPermissions(TermuxIntegrationService.RUN_COMMAND_PERMISSION)

        val pending = async { termux.executeCommand("echo hi", workingDir = "~/proj", timeout = 10.seconds) }
        var sent: Intent? = null
        repeat(200) {
            if (sent == null) sent = shadowOf(app).nextStartedService
            if (sent == null) delay(10)
        }
        val intent = assertNotNullAnd(sent)
        assertEquals("com.termux.RUN_COMMAND", intent.action)
        assertEquals("com.termux.app.RunCommandService", intent.component?.className)
        assertEquals("/data/data/com.termux/files/usr/bin/bash", intent.getStringExtra("com.termux.RUN_COMMAND_PATH"))
        assertArrayEquals(arrayOf("-c", "cd ~/'proj' && echo hi"), intent.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS"))
        assertTrue(intent.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND", false))

        // Termux fills the result bundle into our PendingIntent's intent and sends it
        @Suppress("DEPRECATION")
        val resultIntent = intent.getParcelableExtra<PendingIntent>("com.termux.RUN_COMMAND_PENDING_INTENT")
        val saved = Intent(shadowOf(assertNotNullAnd(resultIntent)).savedIntent)
        assertEquals(TermuxResultReceiver::class.java.name, saved.component?.className)
        saved.putExtra(TermuxResultParser.EXTRA_RESULT_BUNDLE, Bundle().apply {
            putString("stdout", "hi\n"); putString("stderr", ""); putInt("exitCode", 0); putInt("err", -1)
        })
        TermuxResultReceiver().onReceive(app, saved)

        val result = pending.await()
        assertEquals(0, result.exitCode)
        assertEquals("hi", result.stdout)
    }

    @Test
    fun `no answer from Termux times out instead of waiting forever`() = runBlocking {
        installTermux()
        shadowOf(app).grantPermissions(TermuxIntegrationService.RUN_COMMAND_PERMISSION)
        val r = termux.executeCommand("sleep 100", timeout = 200.milliseconds)
        assertEquals(TermuxIntegrationService.RESULT_TIMEOUT, r.exitCode)
    }

    private fun <T> assertNotNullAnd(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
