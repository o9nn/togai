package org.ninelym.layla.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushMessageRouterTest {

    @Test
    fun `data notification keeps actions, channel, schedule and extra data`() {
        val route = PushMessageRouter.route(
            mapOf(
                "title" to "Hi", "body" to "There", "channel" to "ai_responses", "id" to "n1",
                "send_at" to "5000", "conversation" to "c9",
                "actions" to """[{"id":"open","title":"Open","type":"view"},{"id":"x","title":"X"}]"""
            ),
            now = 1000
        ) as PushRoute.ShowNotification
        assertEquals(5000L, route.sendAt)
        val n = route.notification
        assertEquals("n1", n.id)
        assertEquals("ai_responses", n.channelId)
        assertEquals(listOf(ActionType.VIEW, ActionType.CUSTOM), n.actions.map { it.actionType })
        assertEquals(mapOf("conversation" to "c9"), n.data)
    }

    @Test
    fun `notification payload is used when data has no body`() {
        val route = PushMessageRouter.route(emptyMap(), "T", "B", "mid") as PushRoute.ShowNotification
        assertEquals("T", route.notification.title)
        assertEquals("B", route.notification.body)
        assertEquals("mid", route.notification.id)
        assertEquals("messages", route.notification.channelId)
        assertNull(route.sendAt)
    }

    @Test
    fun `workflow messages run a workflow with the other keys as variables`() {
        val route = PushMessageRouter.route(mapOf("type" to "workflow", "workflow_id" to "w1", "city" to "Oslo"))
        assertEquals(PushRoute.RunWorkflow("w1", mapOf("city" to "Oslo")), route)
    }

    @Test
    fun `malformed messages are rejected with a reason`() {
        assertTrue(PushMessageRouter.route(mapOf("type" to "workflow")) is PushRoute.Rejected)
        assertTrue(PushMessageRouter.route(mapOf("title" to "no body")) is PushRoute.Rejected)
        assertTrue(PushMessageRouter.route(mapOf("type" to "nope", "body" to "x")) is PushRoute.Rejected)
        assertTrue(PushMessageRouter.route(mapOf("body" to "x", "actions" to "{bad")) is PushRoute.Rejected)
    }
}
