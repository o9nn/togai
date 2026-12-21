package org.ninelym.testing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * A small real HTTP server speaking the OpenAI chat API subset the app uses (`GET /models`,
 * `POST /chat/completions` streamed or not, `POST /images/generations`), so the app's real HTTP
 * client code is exercised in tests. It records every chat request it receives; [reply] decides
 * what the "model" answers, and [failWith] makes chat requests fail with that HTTP status.
 */
class ChatCompletionsServer(
    private val models: List<String> = listOf("test-model"),
    var reply: (messages: List<Pair<String, String>>) -> String = { "reply ${it.size}" }
) : AutoCloseable {

    /** One received chat request: its messages as (role, content) pairs. */
    data class ChatRequest(val model: String, val messages: List<Pair<String, String>>, val stream: Boolean)

    /** Chat requests received, in order. */
    val requests: MutableList<ChatRequest> = Collections.synchronizedList(mutableListOf())

    /** When set, chat requests answer with this HTTP status and an error body. */
    @Volatile var failWith: Int? = null

    private val json = Json { ignoreUnknownKeys = true }
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** Base URL including the API version prefix. */
    val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) { client.use { runCatching { handle(it) } } }
            }
        }
    }

    private fun handle(client: Socket) {
        val input = client.getInputStream().buffered()
        fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1 || c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }
        val (method, path) = readLine().split(" ").let { it[0] to it[1] }
        var length = 0
        while (true) {
            val header = readLine()
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(":").trim().toInt()
        }
        val body = ByteArray(length).also { var read = 0; while (read < length) read += input.read(it, read, length - read) }
        val out = client.getOutputStream()
        fun respond(status: String, contentType: String, content: String) {
            val bytes = content.toByteArray()
            out.write("HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
        }
        when {
            method == "GET" && path == "/v1/models" -> respond("200 OK", "application/json", buildJsonObject {
                put("data", buildJsonArray { models.forEach { add(buildJsonObject { put("id", it) }) } })
            }.toString())
            method == "POST" && path == "/v1/chat/completions" -> {
                val request = json.parseToJsonElement(String(body)).jsonObject
                val messages = request["messages"]!!.jsonArray.map {
                    val m = it.jsonObject
                    m["role"]!!.jsonPrimitive.content to (m["content"] as? JsonPrimitive)?.content.orEmpty()
                }
                val stream = request["stream"]?.jsonPrimitive?.boolean == true
                requests += ChatRequest(request["model"]!!.jsonPrimitive.content, messages, stream)
                failWith?.let { code ->
                    respond("$code Error", "application/json", """{"error":{"message":"server failure $code"}}""")
                    return
                }
                val text = reply(messages)
                if (stream) {
                    val events = StringBuilder()
                    // Stream word by word, as a model server does
                    text.split(Regex("(?<= )")).forEach { piece ->
                        events.append("data: ").append(buildJsonObject {
                            put("choices", buildJsonArray { add(buildJsonObject { put("delta", buildJsonObject { put("content", piece) }) }) })
                        }).append("\n\n")
                    }
                    events.append("data: [DONE]\n\n")
                    respond("200 OK", "text/event-stream", events.toString())
                } else {
                    respond("200 OK", "application/json", buildJsonObject {
                        put("choices", buildJsonArray {
                            add(buildJsonObject { put("message", buildJsonObject { put("role", "assistant"); put("content", text) }) })
                        })
                    }.toString())
                }
            }
            else -> respond("404 Not Found", "application/json", JsonObject(emptyMap()).toString())
        }
    }

    override fun close() = socket.close()

    companion object {
        /** A base URL nothing listens on: every request fails to connect. */
        fun deadUrl(): String {
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            return "http://127.0.0.1:$port/v1"
        }
    }
}
