package org.ninecog.cognitive.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.ninecog.cognitive.distributed.DistributedCognitiveSynchronization
import org.ninecog.cognitive.embodiment.DOMInteraction
import org.ninecog.cognitive.embodiment.DOMInteractionType
import org.ninecog.cognitive.embodiment.Unity3DBinding
import org.ninecog.cognitive.embodiment.UnitySession
import org.ninecog.cognitive.embodiment.UserBehaviorData
import org.ninecog.cognitive.embodiment.WebAgentBinding
import org.ninecog.cognitive.embodiment.WebMediaType
import org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot

/**
 * Embedded HTTP/WebSocket server of the cognitive mesh (Ktor with the CIO engine, which runs on the
 * JVM and on Android). Bodies are JSON (kotlinx.serialization). Usually started through
 * [CognitiveMeshAPI.start]; [start] and [stop] are explicit, and [port] 0 binds a free port.
 *
 * Core routes, always served:
 * - `GET  /api/v1/health`: server and mesh liveness, which optional routes are served
 * - `GET  /api/v1/mesh/status`: [CognitiveMeshAPI.getMeshStatus]
 * - `GET  /api/v1/timecrystal`: [CognitiveMeshAPI.getTimeCrystalState], a
 *   [org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot]
 * - `POST /api/v1/agents/register`: [AgentRegistrationRequest] → [AgentRegistrationResponse]
 * - `GET  /api/v1/agents/{agentId}/status`: [AgentCognitiveState] (404 for an unknown agent)
 * - `POST /api/v1/agents/{agentId}/sensors`: a sensor reading (`sensorType`, `data` (any JSON),
 *   `modality`, `processingDepth`, `contextRelevance`, `importance`) → [SensorDataResponse]
 * - `GET  /api/v1/agents/{agentId}/effectors`: [EffectorActionsResponse]
 * - `POST /api/v1/agents/{agentId}/actions`: [ActionRequest] → [ActionRequestResponse]
 * - `WS   /ws/mesh`: the current [MeshUpdate], then every update of [CognitiveMeshAPI.getMeshUpdateStream]
 * - `WS   /ws/agents/{agentId}`: `{"type":"agent-update", ...AgentUpdate}` snapshots and
 *   `{"type":"action", ...ActionDispatch}` for each action requested for the agent
 *
 * With a [WebAgentBinding] (the routes its JavaScript SDK calls):
 * - `POST /web/{agentId}/dom`: [DOMInteraction] JSON → [org.ninecog.cognitive.embodiment.DOMInteractionResponse]
 * - `POST /web/{agentId}/behavior`: [UserBehaviorData] → [org.ninecog.cognitive.embodiment.UserBehaviorResponse]
 * - `POST /web/{agentId}/media`: `{"mediaType": "camera"|"microphone"|"screen", "data": {...}}` →
 *   [org.ninecog.cognitive.embodiment.MediaCaptureResponse]
 * - `GET  /web/{agentId}/recommendations`: list of [org.ninecog.cognitive.embodiment.WebActionRecommendation]
 *
 * With a [Unity3DBinding]: `WS /ws/unity`, the JSON message protocol of
 * [Unity3DBinding.handleTransportMessage]; requested actions for the connected Unity agent are
 * forwarded as `{"type":"action", ...}` messages.
 *
 * With a [DistributedCognitiveSynchronization]: `POST /sync/handshake` and `POST /sync`
 * ([DistributedCognitiveSynchronization.handleHandshakeRequest] and
 * [DistributedCognitiveSynchronization.handleSyncRequest]).
 *
 * Requests with a malformed body get 400 and `{"error": "..."}`. There is no authentication.
 * [corsOrigins] lists the browser origins (e.g. `http://localhost:3000`, or `*` for any) allowed to
 * call the server from a page; none are allowed by default.
 */
class CognitiveMeshServer(
    private val api: CognitiveMeshAPI,
    private val requestedPort: Int = 8080,
    private val host: String = "127.0.0.1",
    private val webBinding: WebAgentBinding? = null,
    private val unityBinding: Unity3DBinding? = null,
    private val sync: DistributedCognitiveSynchronization? = null,
    private val corsOrigins: List<String> = emptyList()
) {
    private var engine: ApplicationEngine? = null
    private var startedAt = 0L

    /** Port the server listens on while running, or -1 when it is not running. */
    @Volatile
    var port: Int = -1
        private set

    /** True between [start] and [stop]. */
    val isRunning: Boolean get() = engine != null

    /**
     * Binds [host]:[requestedPort] and starts serving; returns the bound port (the OS-assigned one
     * when [requestedPort] is 0). Blocks until the port is bound.
     *
     * @throws IllegalStateException if already running.
     */
    @Synchronized
    fun start(): Int {
        check(engine == null) { "Mesh server already running on port $port" }
        val server = embeddedServer(CIO, port = requestedPort, host = host) {
            install(WebSockets)
            if (corsOrigins.isNotEmpty()) install(CORS) {
                corsOrigins.forEach { origin ->
                    if (origin == "*") anyHost() else {
                        val uri = java.net.URI(origin)
                        val authority = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
                        allowHost(authority, schemes = listOf(uri.scheme ?: "http"))
                    }
                }
                allowHeader(HttpHeaders.ContentType)
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Post)
            }
            routing {
                coreRoutes()
                webBinding?.let { webRoutes(it) }
                unityBinding?.let { unityRoutes(it) }
                sync?.let { syncRoutes(it) }
            }
        }
        try {
            server.start(wait = false)
            port = runBlocking { server.resolvedConnectors().first().port }
        } catch (e: Exception) {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
            throw e
        }
        engine = server
        startedAt = System.currentTimeMillis()
        return port
    }

    /** Stops serving and closes open connections; does nothing when not running. */
    @Synchronized
    fun stop() {
        engine?.stop(gracePeriodMillis = 200, timeoutMillis = 2_000)
        engine = null
        port = -1
    }

    // ---------------------------------------------------------------- core

    private fun Route.coreRoutes() {
        get("/api/v1/health") {
            val status = api.getMeshStatus()
            call.respondJson(HttpStatusCode.OK, JsonObject(mapOf(
                "status" to JsonPrimitive("ok"),
                "uptimeMs" to JsonPrimitive(System.currentTimeMillis() - startedAt),
                "agents" to JsonPrimitive(status.agents.toInt()),
                "systemHealth" to JsonPrimitive(status.systemHealth),
                "webRoutes" to JsonPrimitive(webBinding != null),
                "unityRoutes" to JsonPrimitive(unityBinding != null),
                "syncRoutes" to JsonPrimitive(sync != null)
            )))
        }
        get("/api/v1/mesh/status") {
            call.respondJson(HttpStatusCode.OK, meshStatusJson(api.getMeshStatus()))
        }
        get("/api/v1/timecrystal") {
            call.respondJson(HttpStatusCode.OK, TimeCrystalSnapshot.serializer(), api.getTimeCrystalState())
        }
        post("/api/v1/agents/register") {
            val request = call.decode(AgentRegistrationRequest.serializer()) ?: return@post
            call.respondJson(HttpStatusCode.OK, AgentRegistrationResponse.serializer(), api.registerAgent(request))
        }
        get("/api/v1/agents/{agentId}/status") {
            val state = api.getAgentCognitiveState(call.agentId)
            if (state == null) call.respondError(HttpStatusCode.NotFound, "Agent not found")
            else call.respondJson(HttpStatusCode.OK, AgentCognitiveState.serializer(), state)
        }
        post("/api/v1/agents/{agentId}/sensors") {
            val body = call.decodeObject() ?: return@post
            val request = try {
                SensorDataRequest(
                    sensorType = body.string("sensorType") ?: throw IllegalArgumentException("sensorType is required"),
                    data = body["data"]?.let { JsonPlain.toPlain(it) } ?: emptyMap<String, Any>(),
                    modality = body.float("modality"),
                    processingDepth = body.float("processingDepth"),
                    contextRelevance = body.float("contextRelevance"),
                    importance = body.float("importance")
                )
            } catch (e: IllegalArgumentException) {
                return@post call.respondError(HttpStatusCode.BadRequest, e.message ?: "invalid sensor reading")
            }
            val response = api.submitSensorData(call.agentId, request)
            val status = when {
                response.success -> HttpStatusCode.OK
                response.cognitiveResponse == null -> HttpStatusCode.NotFound
                else -> HttpStatusCode.UnprocessableEntity
            }
            call.respondJson(status, SensorDataResponse.serializer(), response)
        }
        get("/api/v1/agents/{agentId}/effectors") {
            val known = api.getAgentCognitiveState(call.agentId) != null
            call.respondJson(
                if (known) HttpStatusCode.OK else HttpStatusCode.NotFound,
                EffectorActionsResponse.serializer(), api.getAvailableActions(call.agentId)
            )
        }
        post("/api/v1/agents/{agentId}/actions") {
            val request = call.decode(ActionRequest.serializer()) ?: return@post
            val known = api.getAgentCognitiveState(call.agentId) != null
            val response = api.requestAction(call.agentId, request)
            val status = when {
                response.accepted -> HttpStatusCode.OK
                !known -> HttpStatusCode.NotFound
                else -> HttpStatusCode.BadRequest
            }
            call.respondJson(status, ActionRequestResponse.serializer(), response)
        }
        webSocket("/ws/mesh") {
            val sendLock = Mutex()
            val sender = launch {
                sendLock.withLock { sendJson(meshUpdateJson(api.currentMeshUpdate())) }
                api.liveMeshUpdates().collect { update -> sendLock.withLock { sendJson(meshUpdateJson(update)) } }
            }
            drainIncoming(sender)
        }
        webSocket("/ws/agents/{agentId}") {
            val agentId = call.parameters["agentId"].orEmpty()
            if (api.agentUpdate(agentId) == null) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Agent not found"))
                return@webSocket
            }
            val jobs = forwardActions(agentId)
            jobs += launch {
                api.getAgentStream(agentId).collect { update -> sendSerialized(agentUpdateJson(update)) }
            }
            drainIncoming(*jobs.toTypedArray())
        }
    }

    // ---------------------------------------------------------------- web agents

    private fun Route.webRoutes(binding: WebAgentBinding) {
        post("/web/{agentId}/dom") {
            val body = call.decodeObject() ?: return@post
            val interaction = try {
                DOMInteraction(
                    type = DOMInteractionType.valueOf(body.string("type")?.uppercase() ?: throw IllegalArgumentException("type is required")),
                    elementId = body.string("elementId") ?: throw IllegalArgumentException("elementId is required"),
                    elementData = (body["elementData"] as? JsonObject)?.let { JsonPlain.toMap(it) } ?: emptyMap(),
                    timestamp = (body["timestamp"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong() ?: System.currentTimeMillis()
                )
            } catch (e: IllegalArgumentException) {
                return@post call.respondError(HttpStatusCode.BadRequest, e.message ?: "invalid DOM interaction")
            }
            val response = binding.handleDOMInteraction(call.agentId, interaction)
            call.respondJson(if (response.success) HttpStatusCode.OK else HttpStatusCode.NotFound,
                org.ninecog.cognitive.embodiment.DOMInteractionResponse.serializer(), response)
        }
        post("/web/{agentId}/behavior") {
            val data = call.decode(UserBehaviorData.serializer()) ?: return@post
            val response = binding.processUserBehavior(call.agentId, data)
            call.respondJson(if (response.processed) HttpStatusCode.OK else HttpStatusCode.NotFound,
                org.ninecog.cognitive.embodiment.UserBehaviorResponse.serializer(), response)
        }
        post("/web/{agentId}/media") {
            val body = call.decodeObject() ?: return@post
            val type = body.string("mediaType")?.let { name -> WebMediaType.values().firstOrNull { it.name.equals(name, ignoreCase = true) } }
                ?: return@post call.respondError(HttpStatusCode.BadRequest, "mediaType must be one of ${WebMediaType.values().joinToString { it.name.lowercase() }}")
            val data = (body["data"] as? JsonObject)?.let { JsonPlain.toMap(it) } ?: emptyMap()
            val response = binding.handleMediaCapture(call.agentId, type, data)
            call.respondJson(if (response.processed) HttpStatusCode.OK else HttpStatusCode.NotFound,
                org.ninecog.cognitive.embodiment.MediaCaptureResponse.serializer(), response)
        }
        get("/web/{agentId}/recommendations") {
            if (binding.getAgent(call.agentId) == null) return@get call.respondError(HttpStatusCode.NotFound, "Web agent not found")
            val recommendations = binding.getWebActionRecommendations(call.agentId)
            call.respondText(
                JsonPlain.json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(org.ninecog.cognitive.embodiment.WebActionRecommendation.serializer()),
                    recommendations
                ),
                ContentType.Application.Json
            )
        }
    }

    // ---------------------------------------------------------------- Unity

    private fun Route.unityRoutes(binding: Unity3DBinding) {
        webSocket("/ws/unity") {
            val session = UnitySession()
            val sendLock = Mutex()
            var forwarding: List<Job> = emptyList()
            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val reply = binding.handleTransportMessage(session, frame.readText())
                    sendLock.withLock { send(Frame.Text(reply)) }
                    val agentId = session.agentId
                    if (agentId != null && forwarding.isEmpty()) {
                        forwarding = listOf(launch {
                            api.getActionStream(agentId).collect { action ->
                                sendLock.withLock { sendJson(actionJson(action)) }
                            }
                        })
                    }
                }
            } finally {
                forwarding.forEach { it.cancel() }
                session.agentId?.let { binding.disconnectUnityClient(it) }
            }
        }
    }

    // ---------------------------------------------------------------- sync

    private fun Route.syncRoutes(node: DistributedCognitiveSynchronization) {
        post("/sync/handshake") {
            val reply = node.handleHandshakeRequest(call.receiveText())
            call.respondText(reply.body, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
        post("/sync") {
            val body = call.receiveText()
            val reply = node.handleSyncRequest(body, body.toByteArray().size.toLong())
            call.respondText(reply.body, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
    }

    // ---------------------------------------------------------------- helpers

    private val ApplicationCall.agentId: String get() = parameters["agentId"].orEmpty()

    private suspend fun <T> ApplicationCall.decode(serializer: KSerializer<T>): T? = try {
        JsonPlain.json.decodeFromString(serializer, receiveText())
    } catch (e: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalid request body: ${e.message}"); null
    } catch (e: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "invalid request body: ${e.message}"); null
    }

    private suspend fun ApplicationCall.decodeObject(): JsonObject? = try {
        JsonPlain.json.parseToJsonElement(receiveText()).jsonObject
    } catch (e: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalid JSON: ${e.message}"); null
    } catch (e: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "expected a JSON object"); null
    }

    private suspend fun ApplicationCall.respondError(status: HttpStatusCode, message: String) =
        respondJson(status, JsonObject(mapOf("error" to JsonPrimitive(message))))

    private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonElement) =
        respondText(body.toString(), ContentType.Application.Json, status)

    private suspend fun <T> ApplicationCall.respondJson(status: HttpStatusCode, serializer: KSerializer<T>, value: T) =
        respondText(JsonPlain.json.encodeToString(serializer, value), ContentType.Application.Json, status)

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.float(key: String): Float =
        (this[key] as? JsonPrimitive)?.content?.toFloatOrNull() ?: throw IllegalArgumentException("$key must be a number")

    /** Forwards the agent's requested actions; the returned job is collecting once this returns. */
    private suspend fun DefaultWebSocketServerSession.forwardActions(agentId: String): MutableList<Job> {
        val subscribed = CompletableDeferred<Unit>()
        val job = launch {
            api.getActionStream(agentId)
                .onSubscription { subscribed.complete(Unit) }
                .collect { action -> sendSerialized(actionJson(action)) }
        }
        subscribed.await()
        return mutableListOf(job)
    }

    private val sessionSendLocks = java.util.concurrent.ConcurrentHashMap<DefaultWebSocketServerSession, Mutex>()

    /** Sends [json] as a text frame, one sender at a time per session. */
    private suspend fun DefaultWebSocketServerSession.sendSerialized(json: JsonElement) {
        val lock = sessionSendLocks.getOrPut(this) { Mutex() }
        lock.withLock { sendJson(json) }
    }

    private suspend fun DefaultWebSocketServerSession.sendJson(json: JsonElement) = send(Frame.Text(json.toString()))

    /** Reads (and ignores) client frames until the client closes, then stops [jobs]. */
    private suspend fun DefaultWebSocketServerSession.drainIncoming(vararg jobs: Job) {
        try {
            for (frame in incoming) { /* clients only listen on these streams */ }
        } finally {
            jobs.forEach { it.cancel() }
            sessionSendLocks.remove(this)
        }
    }

    private fun meshStatusJson(status: MeshStatusResponse): JsonObject = JsonObject(mapOf(
        "agents" to JsonPrimitive(status.agents),
        "sensors" to JsonPrimitive(status.sensors),
        "effectors" to JsonPrimitive(status.effectors),
        "state" to JsonPrimitive(status.state),
        "totalAtoms" to JsonPrimitive(status.totalAtoms),
        "activeFragments" to JsonPrimitive(status.activeFragments),
        "systemHealth" to JsonPrimitive(status.systemHealth),
        "averageAttention" to JsonPrimitive(status.averageAttention),
        "meshTensor" to JsonPlain.fromPlain(mapOf(
            "modality" to status.meshTensor.modality,
            "depth" to status.meshTensor.depth,
            "context" to status.meshTensor.context,
            "salience" to status.meshTensor.salience,
            "autonomyIndex" to status.meshTensor.autonomyIndex
        ))
    ))

    private fun meshUpdateJson(update: MeshUpdate): JsonElement =
        withType("mesh-update", JsonPlain.json.encodeToJsonElement(MeshUpdate.serializer(), update))

    private fun actionJson(action: ActionDispatch): JsonElement =
        withType("action", JsonPlain.json.encodeToJsonElement(ActionDispatch.serializer(), action))

    private fun agentUpdateJson(update: AgentUpdate): JsonElement = JsonObject(mapOf(
        "type" to JsonPrimitive("agent-update"),
        "agentId" to JsonPrimitive(update.agentId),
        "timestamp" to JsonPrimitive(update.timestamp),
        "status" to JsonPrimitive(update.status),
        "cognitiveState" to JsonPlain.json.encodeToJsonElement(AgentCognitiveState.serializer(), update.cognitiveState),
        "availableActions" to JsonPrimitive(update.availableActions),
        "sensorData" to JsonPlain.fromPlain(update.sensorData)
    ))

    private fun withType(type: String, element: JsonElement): JsonElement =
        JsonObject(mapOf("type" to JsonPrimitive(type)) + element.jsonObject)
}
