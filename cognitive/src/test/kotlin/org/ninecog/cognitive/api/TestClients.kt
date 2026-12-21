package org.ninecog.cognitive.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real HTTP client for tests against a running mesh server. */
class HttpTestClient(private val baseUrl: String) {
    /** Shared OkHttp client. */
    val http: OkHttpClient = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

    /** Status code and body of a GET. */
    fun get(path: String): Pair<Int, String> =
        http.newCall(Request.Builder().url(baseUrl + path).build()).execute().use { it.code to it.body!!.string() }

    /** Status code and body of a JSON POST. */
    fun post(path: String, json: String): Pair<Int, String> =
        http.newCall(
            Request.Builder().url(baseUrl + path).post(json.toRequestBody("application/json".toMediaType())).build()
        ).execute().use { it.code to it.body!!.string() }

    /** Opens a WebSocket at [path] and returns a client collecting its messages. */
    fun webSocket(path: String): WsTestClient = WsTestClient(http, baseUrl.replaceFirst("http", "ws") + path)
}

/** OkHttp WebSocket client that queues received text messages. */
class WsTestClient(http: OkHttpClient, url: String) {
    private val messages = LinkedBlockingQueue<String>()

    /** Close code and reason when the server closed the socket, if it did. */
    @Volatile var closed: Pair<Int, String>? = null

    /** The underlying socket. */
    val socket: WebSocket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) { messages += text }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closed = code to reason
            webSocket.close(code, null)
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (closed == null) closed = -1 to (t.message ?: "failure")
        }
    })

    /** Next message as a JSON object, failing after [seconds]. */
    fun next(seconds: Long = 10): JsonObject {
        val text = messages.poll(seconds, TimeUnit.SECONDS) ?: throw AssertionError("no WebSocket message within $seconds s")
        return Json.parseToJsonElement(text).jsonObject
    }

    /** Next message whose `type` is [type], skipping others. */
    fun nextOfType(type: String, seconds: Long = 10): JsonObject {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (true) {
            val left = (deadline - System.currentTimeMillis()).coerceAtLeast(1)
            val msg = next((left + 999) / 1000)
            if (msg["type"]?.toString()?.trim('"') == type) return msg
            if (System.currentTimeMillis() > deadline) throw AssertionError("no $type message within $seconds s")
        }
    }

    /** Sends [json] and returns the next message. */
    fun request(json: String): JsonObject {
        socket.send(json)
        return next()
    }

    /** Closes the socket normally. */
    fun close() { socket.close(1000, null) }
}

/** [this] JSON member as a plain string (no quotes). */
fun JsonObject.str(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content
