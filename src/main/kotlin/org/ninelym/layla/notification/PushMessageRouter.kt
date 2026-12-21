package org.ninelym.layla.notification

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * What to do with a push (FCM) message.
 */
sealed class PushRoute {
    /** Post [notification], or schedule it for [sendAt] (epoch millis). */
    data class ShowNotification(val notification: Notification, val sendAt: Long?) : PushRoute()
    /** Run workflow [workflowId] in the background with [variables]. */
    data class RunWorkflow(val workflowId: String, val variables: Map<String, String>) : PushRoute()
    /** The message can't be handled; [reason] says why. */
    data class Rejected(val reason: String) : PushRoute()
}

/**
 * Turns a push message into a [PushRoute]. Data payload keys:
 *
 * - `type`: `notification` (default) or `workflow`.
 * - notification: `title`, `body` (required unless the message has a notification payload),
 *   `channel` (a [NotificationService] channel, default `messages`), `id`, `send_at` (epoch millis,
 *   to schedule), `actions` (JSON array of `{"id","title","type"}`, type a [ActionType] name).
 *   Every other key is kept in [Notification.data].
 * - workflow: `workflow_id` (required); every other key becomes a workflow variable.
 */
object PushMessageRouter {
    private val reserved = setOf("type", "title", "body", "channel", "id", "send_at", "actions")
    private val json = Json { ignoreUnknownKeys = true }

    /** Route a message's [data] payload plus its optional notification payload. */
    fun route(
        data: Map<String, String>,
        notificationTitle: String? = null,
        notificationBody: String? = null,
        messageId: String? = null,
        now: Long = System.currentTimeMillis()
    ): PushRoute {
        return when (val type = data["type"]?.lowercase() ?: "notification") {
            "notification" -> {
                val body = data["body"] ?: notificationBody
                    ?: return PushRoute.Rejected("notification message has no body")
                val actions = data["actions"]?.let { parseActions(it) ?: return PushRoute.Rejected("unreadable actions: $it") }
                val sendAt = data["send_at"]?.let { it.toLongOrNull() ?: return PushRoute.Rejected("send_at is not epoch millis: $it") }
                PushRoute.ShowNotification(
                    Notification(
                        id = data["id"] ?: messageId ?: UUID.randomUUID().toString(),
                        channelId = data["channel"] ?: "messages",
                        title = data["title"] ?: notificationTitle ?: "Togai",
                        body = body,
                        timestamp = now,
                        actions = actions.orEmpty(),
                        data = data.filterKeys { it !in reserved }
                    ),
                    sendAt?.takeIf { it > now }
                )
            }
            "workflow" -> {
                val id = data["workflow_id"]?.takeIf { it.isNotBlank() }
                    ?: return PushRoute.Rejected("workflow message has no workflow_id")
                PushRoute.RunWorkflow(id, data.filterKeys { it != "type" && it != "workflow_id" })
            }
            else -> PushRoute.Rejected("unsupported message type '$type'")
        }
    }

    private fun parseActions(text: String): List<NotificationAction>? = runCatching {
        json.parseToJsonElement(text).jsonArray.map { element ->
            val o = element.jsonObject
            NotificationAction(
                id = o.getValue("id").jsonPrimitive.content,
                title = o.getValue("title").jsonPrimitive.content,
                actionType = ActionType.valueOf((o["type"]?.jsonPrimitive?.contentOrNull ?: "CUSTOM").uppercase())
            )
        }
    }.getOrNull()
}
