package org.ninelym.aid.integration

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.ninelym.aid.AIDFramework
import org.ninelym.aid.core.AIDCore
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDResult
import org.ninelym.layla.LaylaAssistant

/** End to end: integration -> hub -> legacy proxy endpoint -> live Layla service. */
class LaylaAIDIntegrationTest {

    @After
    fun tearDown(): Unit = runBlocking {
        LaylaAIDIntegration.getInstance().shutdown()
        LaylaAIDIntegration.reset()
        AIDFramework.resetInstance()
        AIDCore.resetInstance()
    }

    @Test
    fun `legacy proxy endpoints reach the real services`(): Unit = runBlocking {
        val integration = LaylaAIDIntegration.getInstance()
        val init = integration.initialize(laylaAssistant = LaylaAssistant())
        assertTrue("init failed: $init", init is AIDResult.Success)
        assertEquals(IntegrationState.CONNECTED, integration.getState())
        assertTrue("remember" in integration.getLegacyActions().getValue("text_processing"))

        val stored = integration.invokeEndpoint(
            "layla_text_processing", "remember", mapOf("text" to "bridged memory")
        )
        assertTrue("remember failed: $stored", stored is AIDResult.Success)
        val found = integration.invokeEndpoint("layla_text_processing", "search", mapOf("query" to "bridged"))
        assertEquals(1, ((found as AIDResult.Success).data as List<*>).size)

        val bad = integration.invokeEndpoint("layla_chat", "no_such_action")
        assertEquals(AIDErrorCode.INVALID_REQUEST, (bad as AIDResult.Error).code)
    }
}
