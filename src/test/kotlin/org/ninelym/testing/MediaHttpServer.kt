package org.ninelym.testing

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * A small real HTTP server for the media endpoints (`POST /images/generations`,
 * `POST /audio/speech`, `POST /audio/transcriptions`). It records every request (path, headers,
 * raw body) and answers with [respond]. [hold], when set, keeps image requests open until it is
 * counted down (to test cancellation); [requestStarted] is counted down when a request arrives.
 */
class MediaHttpServer(
    /** Status line suffix, content type and body for a request to `path` with `body`. */
    var respond: (path: String, body: ByteArray) -> Triple<Int, String, ByteArray> = { _, _ -> Triple(404, "application/json", "{}".toByteArray()) }
) : AutoCloseable {

    /** One received request. */
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    /** Requests received, in order. */
    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    /** When set, requests wait for this latch before being answered. */
    @Volatile var hold: CountDownLatch? = null

    /** Counted down each time a request arrives. */
    @Volatile var requestStarted: CountDownLatch = CountDownLatch(1)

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
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = readLine()
            if (header.isEmpty()) break
            headers[header.substringBefore(":").trim().lowercase()] = header.substringAfter(":").trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val body = ByteArray(length).also { var read = 0; while (read < length) read += input.read(it, read, length - read) }
        requests += Request(method, path, headers, body)
        requestStarted.countDown()
        hold?.await()
        val (status, type, content) = respond(path, body)
        val out = client.getOutputStream()
        out.write("HTTP/1.1 $status X\r\nContent-Type: $type\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(content)
        out.flush()
    }

    override fun close() {
        hold?.let { while (it.count > 0) it.countDown() }
        socket.close()
    }

    companion object {
        /** A 1x1 PNG. */
        val PNG: ByteArray = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        )

        /** An `/images/generations` response carrying [PNG]. */
        val IMAGE_RESPONSE: ByteArray =
            """{"data":[{"b64_json":"${java.util.Base64.getEncoder().encodeToString(PNG)}"}]}""".toByteArray()
    }
}
