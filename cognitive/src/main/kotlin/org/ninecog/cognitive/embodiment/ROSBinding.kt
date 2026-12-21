package org.ninecog.cognitive.embodiment

import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.api.AgentType
import org.ninecog.cognitive.api.CognitiveMeshAPI
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * ROS (Robot Operating System) Embodiment Binding
 *
 * Provides integration layer between cognitive mesh and ROS-based robotic systems.
 * Topic publishes, poses and sensor readings are submitted to the mesh as sensor data; actions are
 * published over rosbridge when [rosbridgeUrl] is set. [status] reports the connected agents, the
 * last activity and the last error recorded by these operations.
 */
class ROSBinding(
    private val meshAPI: CognitiveMeshAPI,
    /** rosbridge_server WebSocket, e.g. ws://robot.local:9090. Actions fail when unset. */
    private val rosbridgeUrl: String? = null,
    private val http: okhttp3.OkHttpClient = okhttp3.OkHttpClient()
) {

    private val rosAgents = java.util.concurrent.ConcurrentHashMap<String, ROSAgent>()
    private val activeTopics = java.util.concurrent.ConcurrentHashMap<String, ROSTopicStream>()
    private val lastPoses = java.util.concurrent.ConcurrentHashMap<String, ROSPose>()
    private val activity = BindingActivityTracker("ROS")

    /**
     * Connect ROS node to cognitive mesh
     */
    fun connectROSNode(
        nodeName: String,
        robotCapabilities: List<String>,
        rosVersion: String = "ROS2",
        namespace: String = "/"
    ): ROSConnection {

        val registrationRequest = org.ninecog.cognitive.api.AgentRegistrationRequest(
            name = "ROS-$nodeName",
            type = AgentType.ROS_ROBOT,
            capabilities = robotCapabilities + listOf(
                "navigation", "manipulation", "perception", "localization",
                "mapping", "planning", "control", "tf_transforms"
            ),
            autonomyLevel = 0.8f
        )

        val response = meshAPI.registerAgent(registrationRequest)

        val rosAgent = ROSAgent(
            agentId = response.agentId,
            nodeName = nodeName,
            namespace = namespace,
            rosVersion = rosVersion,
            topics = java.util.concurrent.ConcurrentHashMap(),
            isConnected = response.success,
            lastHeartbeat = System.currentTimeMillis()
        )

        rosAgents[response.agentId] = rosAgent
        activity.record(response.success, "registration of $nodeName failed: ${response.message}")

        return ROSConnection(
            agentId = response.agentId,
            nodeName = nodeName,
            success = response.success,
            apiEndpoints = response.apiEndpoints
        )
    }

    /** The local record of a node connected through [connectROSNode], or null for an unknown id. */
    fun getAgent(agentId: String): ROSAgent? = rosAgents[agentId]

    /** Agent counts, last activity and last error recorded by this binding's operations. */
    fun status(): EmbodimentBindingStatus =
        activity.snapshot(rosAgents.size, rosAgents.values.count { it.isConnected })

    /**
     * Publish data to ROS topic through cognitive mesh. On success the topic and message type are
     * recorded in [ROSAgent.topics].
     */
    fun publishToTopic(
        agentId: String,
        topicName: String,
        messageType: String,
        messageData: Map<String, Any>,
        priority: Float = 0.5f
    ): ROSPublishResponse {

        val agent = rosAgents[agentId]
        if (agent == null) {
            activity.record(false, "publish to $topicName for unknown agent $agentId")
            return ROSPublishResponse(false, "ROS agent not found")
        }

        // Create cognitive tensor for ROS message
        val messageTensor = CognitiveTensor(
            modality = calculateModalityForTopic(topicName, messageType),
            depth = calculateMessageComplexity(messageData),
            context = calculateTopicContext(topicName),
            salience = priority,
            autonomyIndex = 0.8f
        )

        // Submit as sensor data
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "ros-topic-$topicName",
            data = ROSMessage(topicName, messageType, messageData),
            modality = messageTensor.modality,
            processingDepth = messageTensor.depth,
            contextRelevance = messageTensor.context,
            importance = messageTensor.salience
        )

        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "publish to $topicName rejected: ${response.message}")

        if (response.success) {
            // Update topic tracking
            val topicId = "${agentId}-${topicName}"
            activeTopics[topicId] = ROSTopicStream(
                agentId = agentId,
                topicName = topicName,
                messageType = messageType,
                lastPublish = System.currentTimeMillis(),
                messageCount = (activeTopics[topicId]?.messageCount ?: 0) + 1,
                isActive = true
            )
            agent.topics[topicName] = messageType
            agent.lastHeartbeat = System.currentTimeMillis()
        }

        return ROSPublishResponse(
            success = response.success,
            message = response.message,
            cognitiveProcessing = response.cognitiveResponse,
            topicId = topicName,
            messageId = System.currentTimeMillis().toString()
        )
    }

    /**
     * Subscribe to cognitive recommendations for ROS actions
     */
    fun getROSActionRecommendations(agentId: String): List<ROSActionRecommendation> {
        val actionsResponse = meshAPI.getAvailableActions(agentId)

        return actionsResponse.actions.mapNotNull { action ->
            when (action.id) {
                "ros-move" -> ROSActionRecommendation(
                    actionType = ROSActionType.NAVIGATION,
                    topicName = "/cmd_vel",
                    messageType = "geometry_msgs/Twist",
                    parameters = action.parameters,
                    priority = action.priority,
                    description = action.description
                )
                "ros-publish" -> ROSActionRecommendation(
                    actionType = ROSActionType.COMMUNICATION,
                    topicName = action.parameters["topic"] ?: "/status",
                    messageType = "std_msgs/String",
                    parameters = action.parameters,
                    priority = action.priority,
                    description = action.description
                )
                else -> null
            }
        }
    }

    /**
     * Update robot pose/odometry data. Salience is the distance moved since the previous pose
     * reported for this agent (from the frame origin for the first pose), 1 m or more giving 1.0,
     * floored at 0.1. Modality, depth and context are fixed (0.9, 0.7, 0.8).
     */
    fun updateRobotPose(
        agentId: String,
        pose: ROSPose,
        frameId: String = "base_link",
        childFrameId: String = "odom"
    ): Boolean {

        val poseTensor = CognitiveTensor(
            modality = 0.9f, // Spatial awareness is high modality
            depth = 0.7f,
            context = 0.8f, // Pose is contextually important
            salience = calculatePoseSalience(lastPoses[agentId], pose),
            autonomyIndex = 0.8f
        )

        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "ros-pose",
            data = ROSOdometry(pose, frameId, childFrameId),
            modality = poseTensor.modality,
            processingDepth = poseTensor.depth,
            contextRelevance = poseTensor.context,
            importance = poseTensor.salience
        )

        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "pose update rejected: ${response.message}")
        if (response.success) {
            lastPoses[agentId] = pose
            rosAgents[agentId]?.lastHeartbeat = System.currentTimeMillis()
        }
        return response.success
    }

    /**
     * Process sensor data (laser scan, camera, etc.). The tensor and both recommendation lists are
     * computed from [sensorData] as described on [ROSSensorResponse].
     */
    fun processSensorData(
        agentId: String,
        sensorType: ROSSensorType,
        sensorData: Map<String, Any>
    ): ROSSensorResponse {

        val analysis = analyzeSensor(sensorType, sensorData)

        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "ros-sensor-${sensorType.name.lowercase()}",
            data = sensorData,
            modality = analysis.modality,
            processingDepth = analysis.depth,
            contextRelevance = analysis.context,
            importance = analysis.salience
        )

        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "${sensorType.name} reading rejected: ${response.message}")
        if (response.success) rosAgents[agentId]?.lastHeartbeat = System.currentTimeMillis()

        return ROSSensorResponse(
            processed = response.success,
            sensorType = sensorType,
            cognitiveAnalysis = response.cognitiveResponse,
            navigationRecommendations = if (response.success) analysis.navigation else emptyList(),
            perceptionInsights = if (response.success) analysis.perception else emptyList()
        )
    }

    /**
     * Execute ROS action based on cognitive recommendation: sends a rosbridge `advertise` and
     * `publish` for the action's topic. rosbridge does not acknowledge publishes, so the result
     * only says whether the frames were sent. When they were, the topic is recorded in the agent's
     * [ROSAgent.topics].
     */
    fun executeROSAction(
        agentId: String,
        action: ROSActionRecommendation
    ): ROSActionResult {

        val startTime = System.currentTimeMillis()
        val outcome = publishViaRosbridge(action)
        val executionTime = System.currentTimeMillis() - startTime
        activity.record(outcome.isSuccess, "rosbridge publish to ${action.topicName} failed: ${outcome.exceptionOrNull()?.message}")
        if (outcome.isSuccess) {
            rosAgents[agentId]?.let {
                it.topics[action.topicName] = action.messageType
                it.lastHeartbeat = System.currentTimeMillis()
            }
        }
        val fields = action.parameters.keys.sorted().joinToString(", ")

        return ROSActionResult(
            actionType = action.actionType,
            framesSent = outcome.isSuccess,
            executionTime = executionTime,
            result = outcome.fold(
                onSuccess = { "Published ${action.messageType} to ${action.topicName} via rosbridge" },
                onFailure = { "Action not executed: ${it.message}" }
            ),
            feedback = outcome.fold(
                onSuccess = { url ->
                    "Sent advertise and publish frames to $url for ${action.topicName} with fields [$fields] " +
                        "in $executionTime ms; rosbridge does not acknowledge publishes, so delivery to subscribers is unconfirmed"
                },
                onFailure = { "No publish frame sent for ${action.topicName}: ${it.message}" }
            )
        )
    }

    private fun calculateModalityForTopic(topicName: String, messageType: String): Float {
        return when {
            topicName.contains("camera") || messageType.contains("Image") -> 0.9f
            topicName.contains("scan") || messageType.contains("LaserScan") -> 0.8f
            topicName.contains("cmd_vel") || messageType.contains("Twist") -> 0.7f
            topicName.contains("odom") -> 0.8f
            else -> 0.6f
        }
    }

    private fun calculateMessageComplexity(messageData: Map<String, Any>): Float {
        val fieldCount = messageData.size
        val hasNestedStructures = messageData.values.any { it is Map<*, *> || it is List<*> }

        var complexity = fieldCount.toFloat() / 20f
        if (hasNestedStructures) complexity += 0.3f

        return complexity.coerceIn(0.1f, 1.0f)
    }

    private fun calculateTopicContext(topicName: String): Float {
        return when {
            topicName.contains("emergency") || topicName.contains("alert") -> 0.9f
            topicName.contains("navigation") || topicName.contains("cmd") -> 0.8f
            topicName.contains("status") || topicName.contains("diagnostic") -> 0.7f
            else -> 0.6f
        }
    }

    private fun calculatePoseSalience(previous: ROSPose?, pose: ROSPose): Float {
        val from = previous?.position ?: ROSPoint(0f, 0f, 0f)
        val dx = (pose.position.x - from.x).toDouble()
        val dy = (pose.position.y - from.y).toDouble()
        val dz = (pose.position.z - from.z).toDouble()
        return sqrt(dx * dx + dy * dy + dz * dz).toFloat().coerceIn(0.1f, 1.0f)
    }

    private class SensorAnalysis(
        val modality: Float,
        val depth: Float,
        val context: Float,
        val salience: Float,
        val navigation: List<String>,
        val perception: List<String>
    )

    private fun analyzeSensor(type: ROSSensorType, data: Map<String, Any>): SensorAnalysis {
        val expected = type.expectedFields
        val missing = expected.filter { data[it] == null }
        val modality = Payload.fraction(expected.size - missing.size, expected.size)
        val context = Payload.fraction(data.keys.count { it in expected }, data.size)
        val depth = Payload.volume(Payload.leafCount(data), 10_000)
        val navigation = mutableListOf<String>()
        val perception = mutableListOf<String>()
        var salience = 0.1f

        when (type) {
            ROSSensorType.LASER_SCAN -> {
                val ranges = Payload.numbers(data["ranges"])
                val rangeMin = Payload.number(data["range_min"]) ?: 0.0
                val rangeMax = Payload.number(data["range_max"])
                val valid = ranges.filter { it.isFinite() && it > rangeMin && (rangeMax == null || it <= rangeMax) }
                if (valid.isEmpty()) {
                    navigation += "NoRangeData: ${ranges.size} ranges, none valid"
                } else {
                    val nearest = valid.min()
                    val scale = rangeMax ?: valid.max()
                    salience = Payload.unit(1.0 - nearest / scale)
                    navigation += proximityAdvice(nearest)
                    val closeShare = valid.count { it < CAUTION_DISTANCE_M }.toDouble() / valid.size
                    if (closeShare > 0.25) {
                        navigation += "PathReplanning: ${Payload.percent(closeShare)} of readings within ${Payload.fmt(CAUTION_DISTANCE_M)} m"
                    }
                    perception += "Coverage: ${valid.size} of ${ranges.size} readings valid"
                    perception += "RangeSpread: ${Payload.fmt(nearest)}-${Payload.fmt(valid.max())} m"
                    val jumps = ranges.zipWithNext().count { (a, b) -> a.isFinite() && b.isFinite() && abs(a - b) > DISCONTINUITY_M }
                    if (jumps > 0) perception += "Discontinuities: $jumps jumps over ${Payload.fmt(DISCONTINUITY_M)} m"
                    val angleMin = Payload.number(data["angle_min"])
                    val angleMax = Payload.number(data["angle_max"])
                    if (angleMin != null && angleMax != null && ranges.size > 1) {
                        perception += "AngularResolution: ${Payload.fmt((angleMax - angleMin) / (ranges.size - 1), 4)} rad"
                    }
                }
            }
            ROSSensorType.SONAR -> {
                val range = Payload.number(data["range"])
                val maxRange = Payload.number(data["max_range"])
                if (range == null) {
                    navigation += "NoRangeData: range missing"
                } else {
                    salience = maxRange?.let { Payload.unit(1.0 - range / it) } ?: 0.1f
                    if (maxRange != null && range >= maxRange) {
                        perception += "OutOfRange: no echo within ${Payload.fmt(maxRange)} m"
                    } else {
                        navigation += proximityAdvice(range)
                        perception += "Range: ${Payload.fmt(range)} m"
                    }
                }
            }
            ROSSensorType.IMU -> {
                val accel = Payload.vector(data["linear_acceleration"])?.let(Payload::norm)
                val rate = Payload.vector(data["angular_velocity"])?.let(Payload::norm)
                val accelDeviation = accel?.let { abs(it - GRAVITY) }
                salience = maxOf(
                    accelDeviation?.let { Payload.unit(it / GRAVITY) } ?: 0.1f,
                    rate?.let { Payload.unit(it / Math.PI) } ?: 0.1f
                )
                if (accelDeviation != null && accelDeviation > ACCEL_DEVIATION_LIMIT) {
                    navigation += "SpeedReduction: acceleration deviates ${Payload.fmt(accelDeviation)} m/s^2 from gravity"
                }
                if (rate != null && rate > ANGULAR_RATE_LIMIT) {
                    navigation += "StabilizeHeading: angular rate ${Payload.fmt(rate)} rad/s"
                }
                accel?.let { perception += "AccelerationMagnitude: ${Payload.fmt(it)} m/s^2" }
                rate?.let { perception += "AngularRate: ${Payload.fmt(it)} rad/s" }
            }
            ROSSensorType.GPS -> {
                val lat = Payload.number(data["latitude"])
                val lon = Payload.number(data["longitude"])
                val sigma = Payload.numbers(data["position_covariance"]).firstOrNull()
                    ?.takeIf { it.isFinite() && it >= 0 }?.let { sqrt(it) }
                if (lat == null || lon == null) {
                    navigation += "NoFix: latitude or longitude missing"
                } else {
                    // A less certain fix needs more attention: sigma of 10 m or more gives 1.0
                    salience = sigma?.let { Payload.unit(it / 10.0) } ?: 0.1f
                    navigation += "GlobalLocalization: fix at ${Payload.fmt(lat, 6)}, ${Payload.fmt(lon, 6)}"
                    if (sigma != null && sigma > GPS_SIGMA_LIMIT_M) {
                        navigation += "GlobalLocalizationDegraded: horizontal sigma ${Payload.fmt(sigma)} m"
                    }
                    perception += "Fix: ${Payload.fmt(lat, 6)}, ${Payload.fmt(lon, 6)}" +
                        (sigma?.let { " (sigma ${Payload.fmt(it)} m)" } ?: "")
                    Payload.number(data["altitude"])?.let { perception += "Altitude: ${Payload.fmt(it)} m" }
                }
            }
            ROSSensorType.CAMERA_IMAGE -> {
                val width = Payload.number(data["width"])
                val height = Payload.number(data["height"])
                if (width != null && height != null) {
                    val pixels = width * height
                    salience = Payload.unit(pixels / FULL_HD_PIXELS)
                    perception += "Resolution: ${width.toLong()}x${height.toLong()}"
                    navigation += if (pixels < MIN_NAV_PIXELS) {
                        "LowResolutionImage: ${width.toLong()}x${height.toLong()} is below 320x240 for visual navigation"
                    } else {
                        "VisualNavigation: ${width.toLong()}x${height.toLong()} frame available"
                    }
                }
                (data["encoding"] as? String)?.let { perception += "Encoding: $it" }
            }
            ROSSensorType.POINT_CLOUD -> {
                val points = (data["points"] as? List<*>)?.mapNotNull { Payload.vector(it) } ?: emptyList()
                if (points.isEmpty()) {
                    navigation += "NoPointData: no [x, y, z] points"
                } else {
                    val distances = points.map(Payload::norm)
                    val nearest = distances.min()
                    salience = Payload.unit(1.0 - nearest / distances.max())
                    navigation += proximityAdvice(nearest)
                    perception += "Points: ${points.size}"
                    val extent = (0..2).map { axis -> points.maxOf { it[axis] } - points.minOf { it[axis] } }
                    perception += "Extent: ${extent.joinToString(" x ") { Payload.fmt(it) }} m"
                }
            }
        }
        if (missing.isNotEmpty()) perception += "MissingFields: ${missing.joinToString(", ")}"
        return SensorAnalysis(modality, depth, context, salience, navigation, perception)
    }

    private fun proximityAdvice(nearest: Double): List<String> = when {
        nearest < STOP_DISTANCE_M -> listOf(
            "SpeedReduction: nearest obstacle ${Payload.fmt(nearest)} m",
            "ObstacleAvoidance: nearest obstacle ${Payload.fmt(nearest)} m"
        )
        nearest < CAUTION_DISTANCE_M -> listOf("ObstacleAvoidance: nearest obstacle ${Payload.fmt(nearest)} m")
        else -> emptyList()
    }

    /**
     * Sends the action as a rosbridge v2 `advertise` + `publish` on the action's topic and returns
     * the rosbridge URL the frames went to.
     */
    private fun publishViaRosbridge(action: ROSActionRecommendation): Result<String> {
        val url = rosbridgeUrl ?: return Result.failure(IllegalStateException("no rosbridge connection configured"))
        val opened = java.util.concurrent.CountDownLatch(1)
        var failure: Throwable? = null
        val socket = http.newWebSocket(okhttp3.Request.Builder().url(url).build(), object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { opened.countDown() }
            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                failure = t; opened.countDown()
            }
        })
        if (!opened.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            socket.cancel()
            return Result.failure(IllegalStateException("rosbridge at $url did not answer"))
        }
        failure?.let { return Result.failure(it) }
        fun obj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) = kotlinx.serialization.json.JsonObject(mapOf(*pairs))
        fun str(v: String) = kotlinx.serialization.json.JsonPrimitive(v)
        val msg = kotlinx.serialization.json.JsonObject(action.parameters.mapValues { (_, v) ->
            v.toDoubleOrNull()?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: str(v)
        })
        val sent = socket.send(obj("op" to str("advertise"), "topic" to str(action.topicName), "type" to str(action.messageType)).toString()) &&
            socket.send(obj("op" to str("publish"), "topic" to str(action.topicName), "msg" to msg).toString())
        socket.close(1000, null)
        return if (sent) Result.success(url) else Result.failure(IllegalStateException("rosbridge connection closed before publishing"))
    }

    private companion object {
        const val STOP_DISTANCE_M = 0.5
        const val CAUTION_DISTANCE_M = 1.0
        const val DISCONTINUITY_M = 0.5
        const val GRAVITY = 9.81
        const val ACCEL_DEVIATION_LIMIT = 2.0
        const val ANGULAR_RATE_LIMIT = 1.0
        const val GPS_SIGMA_LIMIT_M = 5.0
        const val FULL_HD_PIXELS = 1920.0 * 1080.0
        const val MIN_NAV_PIXELS = 320.0 * 240.0
    }
}

/**
 * ROS-specific data structures
 */

data class ROSConnection(
    val agentId: String,
    val nodeName: String,
    val success: Boolean,
    val apiEndpoints: org.ninecog.cognitive.api.ApiEndpoints
)

/**
 * Local record of a ROS node registered through [ROSBinding.connectROSNode]. [topics] maps each
 * topic the node has published to (through [ROSBinding.publishToTopic] or a sent
 * [ROSBinding.executeROSAction]) to its message type; [lastHeartbeat] is refreshed on each
 * successful publish, pose update, sensor submission or sent action.
 */
data class ROSAgent(
    val agentId: String,
    val nodeName: String,
    val namespace: String,
    val rosVersion: String,
    val topics: MutableMap<String, String>, // topic name -> message type
    var isConnected: Boolean,
    var lastHeartbeat: Long
)

/**
 * Per-topic publish counter kept by [ROSBinding.publishToTopic] after each successful mesh
 * submission; [isActive] is always set to true.
 */
data class ROSTopicStream(
    val agentId: String,
    val topicName: String,
    val messageType: String,
    var lastPublish: Long,
    var messageCount: Long,
    var isActive: Boolean
)

/**
 * Topic name, message type and field map that [ROSBinding.publishToTopic] submits to the mesh as
 * sensor data.
 */
data class ROSMessage(
    val topicName: String,
    val messageType: String,
    val data: Map<String, Any>
)

/**
 * Robot pose as a [ROSPoint] position and [ROSQuaternion] orientation, passed to
 * [ROSBinding.updateRobotPose].
 */
data class ROSPose(
    val position: ROSPoint,
    val orientation: ROSQuaternion
)

/**
 * Three-component position (x, y, z) used in [ROSPose].
 */
data class ROSPoint(
    val x: Float,
    val y: Float,
    val z: Float
)

/**
 * Orientation quaternion (x, y, z, w) used in [ROSPose]; components are stored as given, not
 * normalised.
 */
data class ROSQuaternion(
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float
)

/**
 * Pose plus frame ids that [ROSBinding.updateRobotPose] submits to the mesh; the defaults there are
 * `base_link` for [frameId] and `odom` for [childFrameId].
 */
data class ROSOdometry(
    val pose: ROSPose,
    val frameId: String,
    val childFrameId: String
)

/**
 * Sensor kinds accepted by [ROSBinding.processSensorData]. [expectedFields] are the ROS message
 * field names the binding reads for that kind; vectors may be given as `{x, y, z}` maps or
 * three-element lists, and `points` as a list of such vectors.
 */
enum class ROSSensorType(val expectedFields: List<String>) {
    LASER_SCAN(listOf("angle_min", "angle_max", "range_min", "range_max", "ranges", "intensities")),
    CAMERA_IMAGE(listOf("width", "height", "encoding", "data")),
    POINT_CLOUD(listOf("points", "width", "height")),
    IMU(listOf("orientation", "angular_velocity", "linear_acceleration")),
    GPS(listOf("latitude", "longitude", "altitude", "position_covariance")),
    SONAR(listOf("range", "min_range", "max_range", "field_of_view"))
}

/**
 * Category of a [ROSActionRecommendation]; [ROSBinding.getROSActionRecommendations] only produces
 * NAVIGATION and COMMUNICATION.
 */
enum class ROSActionType {
    NAVIGATION,
    MANIPULATION,
    PERCEPTION,
    COMMUNICATION,
    CONTROL
}

/**
 * A mesh action mapped onto a ROS topic and message type by
 * [ROSBinding.getROSActionRecommendations]; [parameters] become the `msg` fields that
 * [ROSBinding.executeROSAction] publishes over rosbridge.
 */
data class ROSActionRecommendation(
    val actionType: ROSActionType,
    val topicName: String,
    val messageType: String,
    val parameters: Map<String, String>,
    val priority: Float,
    val description: String
)

/**
 * Result of [ROSBinding.publishToTopic]. [topicId] holds the topic name and [messageId] is the
 * current time in milliseconds as a string.
 */
data class ROSPublishResponse(
    val success: Boolean,
    val message: String,
    val cognitiveProcessing: org.ninecog.cognitive.api.CognitiveProcessingResponse? = null,
    val topicId: String = "",
    val messageId: String = ""
)

/**
 * Result of [ROSBinding.processSensorData]; both lists are empty when the mesh submission fails.
 *
 * The submitted tensor is computed from the reading: modality is the fraction of the type's
 * [ROSSensorType.expectedFields] present, context the fraction of the payload's keys that are
 * expected fields, depth the number of numeric values on a log scale (10 000 values give 1.0), and
 * salience a per-type measure of the readings (nearness of the closest scan/sonar/point return
 * relative to the maximum range, IMU deviation from gravity or angular rate, GPS position sigma,
 * camera pixel count relative to 1920x1080), floored at 0.1 when the needed fields are missing.
 *
 * [navigationRecommendations] come from thresholds on the readings, each with the value that
 * triggered it: obstacles under 0.5 m (`SpeedReduction`, `ObstacleAvoidance`) or 1 m
 * (`ObstacleAvoidance`), more than a quarter of scan readings within 1 m (`PathReplanning`), IMU
 * acceleration more than 2 m/s^2 from gravity or angular rate over 1 rad/s, a GPS fix and a sigma
 * over 5 m, image resolution below or above 320x240, or `NoRangeData`/`NoFix`/`NoPointData` when
 * the needed fields are absent. [perceptionInsights] report measured values (coverage, range
 * spread, discontinuities over 0.5 m, angular resolution, magnitudes, fix, resolution, encoding,
 * point count and extent) and any expected fields missing from the payload.
 */
data class ROSSensorResponse(
    val processed: Boolean,
    val sensorType: ROSSensorType,
    val cognitiveAnalysis: org.ninecog.cognitive.api.CognitiveProcessingResponse?,
    val navigationRecommendations: List<String>,
    val perceptionInsights: List<String>
)

/**
 * Outcome of [ROSBinding.executeROSAction]. [framesSent] is true when the rosbridge advertise and
 * publish frames were written to the socket; rosbridge sends no acknowledgement for a publish, so
 * it does not mean the robot acted. [feedback] says where the frames went and with which message
 * fields, or why none was sent.
 */
data class ROSActionResult(
    val actionType: ROSActionType,
    val framesSent: Boolean,
    val executionTime: Long,
    val result: String,
    val feedback: String
)

/**
 * State of one embodiment binding as recorded by its own operations (registrations, mesh
 * submissions and, for ROS, rosbridge publishes). [lastOperationFailed] is true when the most
 * recent of those operations failed; [lastError] keeps the latest failure message even after
 * later successes. [lastActivity] is null until the first operation.
 */
data class EmbodimentBindingStatus(
    val bindingName: String,
    val registeredAgents: Int,
    val connectedAgents: Int,
    val successfulOperations: Long,
    val failedOperations: Long,
    val lastActivity: Long?,
    val lastError: String?,
    val lastOperationFailed: Boolean
)

/** Thread-safe success/failure log behind each binding's `status()`. */
internal class BindingActivityTracker(private val bindingName: String) {
    private var succeeded = 0L
    private var failed = 0L
    private var lastActivity: Long? = null
    private var lastError: String? = null
    private var lastFailed = false

    /** Records one operation's outcome; [errorMessage] is kept only when it failed. */
    @Synchronized
    fun record(success: Boolean, errorMessage: String) {
        lastActivity = System.currentTimeMillis()
        lastFailed = !success
        if (success) succeeded++ else { failed++; lastError = errorMessage }
    }

    /** The binding's status, given its current [registered] and [connected] agent counts. */
    @Synchronized
    fun snapshot(registered: Int, connected: Int) = EmbodimentBindingStatus(
        bindingName, registered, connected, succeeded, failed, lastActivity, lastError, lastFailed
    )
}

/** Deterministic readers for the loosely typed payload maps the embodiment bindings receive. */
internal object Payload {
    /** [v] as a finite Double, or null when it is not a finite number. */
    fun number(v: Any?): Double? = (v as? Number)?.toDouble()?.takeIf { it.isFinite() }

    /** Numbers in a list, keeping non-finite values so callers can count invalid readings. */
    fun numbers(v: Any?): List<Double> = (v as? List<*>)?.mapNotNull { (it as? Number)?.toDouble() } ?: emptyList()

    /** An `{x, y, z}` map or a three-element numeric list. */
    fun vector(v: Any?): List<Double>? = when (v) {
        is Map<*, *> -> listOf("x", "y", "z").map { number(v[it]) ?: return null }
        is List<*> -> if (v.size == 3) v.map { number(it) ?: return null } else null
        else -> null
    }

    /** Euclidean length of [v]. */
    fun norm(v: List<Double>): Double = sqrt(v.sumOf { it * it })

    /** A scalar's absolute value or a vector's length. */
    fun magnitude(v: Any?): Double? = number(v)?.let { abs(it) } ?: vector(v)?.let(::norm)

    /** Scalar leaves in a nested map/collection payload; a ByteArray counts one per byte. */
    fun leafCount(v: Any?): Int = when (v) {
        null -> 0
        is Map<*, *> -> v.values.sumOf { leafCount(it) }
        is Collection<*> -> v.sumOf { leafCount(it) }
        is ByteArray -> v.size
        else -> 1
    }

    /** [count] on a log scale where [fullAt] maps to 1.0, floored at 0.1. */
    fun volume(count: Int, fullAt: Int): Float =
        (log10(1.0 + count) / log10(1.0 + fullAt)).toFloat().coerceIn(0.1f, 1.0f)

    /** [part] / [total] clamped to 0.1..1.0, or 0.1 when [total] is 0. */
    fun fraction(part: Int, total: Int): Float =
        if (total == 0) 0.1f else (part.toFloat() / total).coerceIn(0.1f, 1.0f)

    /** [v] clamped to the 0.1..1.0 tensor range. */
    fun unit(v: Double): Float = v.toFloat().coerceIn(0.1f, 1.0f)

    /** [v] with [decimals] decimal places, locale-independent. */
    fun fmt(v: Double, decimals: Int = 2): String = String.format(Locale.US, "%.${decimals}f", v)

    /** [share] (0..1) as a rounded percentage string. */
    fun percent(share: Double): String = "${Math.round(share * 100)}%"
}
