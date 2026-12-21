package org.ninelym.aid.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.ninelym.aid.FrameworkState
import org.ninelym.aid.core.AIDCore
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDResult
import org.ninelym.layla.LaylaAssistant
import org.robolectric.RobolectricTestRunner

/** End to end: integration -> framework hub -> legacy proxy endpoint -> live Layla service. */
@RunWith(RobolectricTestRunner::class)
class LaylaAIDIntegrationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private var layla: LaylaAssistant? = null

    @After
    fun tearDown(): Unit = runBlocking {
        LaylaAIDIntegration.getInstance().shutdown()
        LaylaAIDIntegration.reset()
        AIDCore.resetInstance()
        layla?.let(::closeAssistant)
    }

    @Test
    fun `legacy proxy endpoints reach the real services`(): Unit = runBlocking {
        val assistant = LaylaAssistant(ApplicationProvider.getApplicationContext<Context>(), folder.newFolder("data"), folder.newFolder("cache"))
            .also { layla = it }
        val integration = LaylaAIDIntegration.getInstance()
        val init = integration.initialize(laylaAssistant = assistant)
        assertTrue("init failed: $init", init is AIDResult.Success)
        assertEquals(IntegrationState.CONNECTED, integration.getState())
        assertEquals(FrameworkState.READY, integration.getFramework()!!.state.value)
        assertTrue("remember" in integration.getLegacyActions().getValue("text_processing"))
        assertEquals("layla_chat", integration.getEndpointMappings()["chat"])

        // The characters were migrated and the default persona activated
        val framework = integration.getFramework()!!
        assertEquals(setOf("layla", "aria", "marcus", "toga"), framework.getPersonas().map { it.name.lowercase() }.toSet())
        assertEquals("layla", framework.getActivePersona()?.name?.lowercase())

        val stored = integration.invokeEndpoint(
            "layla_text_processing", "remember", mapOf("text" to "bridged memory")
        )
        assertTrue("remember failed: $stored", stored is AIDResult.Success)
        val found = integration.invokeEndpoint("layla_text_processing", "search", mapOf("query" to "bridged"))
        assertEquals(1, (((found as AIDResult.Success).data as Map<*, *>)["hits"] as List<*>).size)

        val bad = integration.invokeEndpoint("layla_chat", "no_such_action")
        assertEquals(AIDErrorCode.INVALID_REQUEST, (bad as AIDResult.Error).code)
        assertTrue(bad.message.contains("create_conversation"))
    }

    @Test
    fun `an unknown default persona fails initialization instead of being ignored`(): Unit = runBlocking {
        val integration = LaylaAIDIntegration.getInstance(IntegrationConfig(enableLegacyBridge = false, defaultPersona = "nobody"))
        val init = integration.initialize()
        assertEquals(AIDErrorCode.PERSONA_NOT_FOUND, (init as AIDResult.Error).code)
        assertEquals(IntegrationState.DISCONNECTED, integration.getState())
    }
}
