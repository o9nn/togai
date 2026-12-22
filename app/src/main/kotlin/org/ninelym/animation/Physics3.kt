package org.ninelym.animation

import kotlinx.serialization.json.JsonObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** What an input or output of a physics setting measures. */
enum class PhysicsValueType {
    /** Sideways translation (chain frame x). */
    X,
    /** Translation along the chain (chain frame y, pointing down the chain). */
    Y,
    /** Rotation. */
    ANGLE
}

/** A range of normalized values: the low end, the rest value and the high end. */
data class PhysicsRange(
    /** Value a parameter at its minimum maps to. */
    val minimum: Float,
    /** Value a parameter at its default maps to. */
    val default: Float,
    /** Value a parameter at its maximum maps to. */
    val maximum: Float
) {
    /**
     * Maps [value] of a parameter whose range is [paramMin]-[paramMax] with default [paramDefault]
     * into this range, piecewise linearly (the default maps to [default], each end to its end).
     */
    fun normalize(value: Float, paramMin: Float, paramDefault: Float, paramMax: Float): Float {
        val v = value.coerceIn(minOf(paramMin, paramMax), maxOf(paramMin, paramMax))
        return when {
            v > paramDefault && paramMax > paramDefault -> default + (v - paramDefault) / (paramMax - paramDefault) * (maximum - default)
            v < paramDefault && paramDefault > paramMin -> default - (paramDefault - v) / (paramDefault - paramMin) * (default - minimum)
            else -> default
        }
    }
}

/** A parameter that moves the root of a pendulum chain. */
data class PhysicsInput(
    /** Source parameter id. */
    val sourceId: String,
    /** Share of the normalized value used, 0-100 (percent). */
    val weight: Float,
    /** Whether it translates the root sideways ([PhysicsValueType.X]), along the chain (Y) or tilts it (ANGLE). */
    val type: PhysicsValueType,
    /** True to negate the value. */
    val reflect: Boolean
)

/** A parameter driven by a particle of a pendulum chain. */
data class PhysicsOutput(
    /** Destination parameter id. */
    val destinationId: String,
    /** Index of the particle read (0 = the root). */
    val vertexIndex: Int,
    /** Factor from the particle's displacement (position units) or angle (radians) to the parameter value. */
    val scale: Float,
    /** How strongly the value replaces the parameter's, 0-100 (percent). */
    val weight: Float,
    /** Whether the sideways displacement (X), the stretch along the chain (Y) or the bend angle (ANGLE) is read. */
    val type: PhysicsValueType,
    /** True to negate the value. */
    val reflect: Boolean
)

/** A particle of a pendulum chain as the file lays it out. */
data class PhysicsParticle(
    /** Rest position, chain frame (x sideways, y down the chain). */
    val x: Float,
    /** Rest position, chain frame. */
    val y: Float,
    /** Share of its velocity a particle keeps over 1/30 s, 0-1 (1 = undamped). */
    val mobility: Float,
    /** Time scale of the particle's motion (smaller = it lags more), > 0. */
    val delay: Float,
    /** Factor on the gravity and wind acting on the particle. */
    val acceleration: Float,
    /** Distance kept from the previous particle (ignored for the root). */
    val radius: Float
)

/** One pendulum chain (e.g. a lock of hair) with the parameters that move it and that it moves. */
data class PhysicsSetting(
    /** Setting id (`PhysicsSetting1`…). */
    val id: String,
    /** The parameters that move the chain's root. */
    val inputs: List<PhysicsInput>,
    /** The parameters the chain drives. */
    val outputs: List<PhysicsOutput>,
    /** The particles, root first; at least two. */
    val particles: List<PhysicsParticle>,
    /** Range translation inputs are normalized into, position units. */
    val positionRange: PhysicsRange,
    /** Range angle inputs are normalized into, degrees. */
    val angleRange: PhysicsRange
)

/**
 * A `.physics3.json` file: the model's pendulum chains and the forces acting on them.
 *
 * Gravity and wind are given as in the file, in Cubism's y-up convention (the usual gravity is
 * (0, −1), i.e. down). [PhysicsSimulator] runs it.
 */
data class Physics3(
    /** The chains. */
    val settings: List<PhysicsSetting>,
    /** Gravity direction, x right / y up; (0, −1) unless the file says otherwise. */
    val gravityX: Float = 0f,
    /** Gravity direction, y component. */
    val gravityY: Float = -1f,
    /** Wind, x right / y up. */
    val windX: Float = 0f,
    /** Wind, y component. */
    val windY: Float = 0f,
    /** Simulation steps per second from `Meta.Fps`, or null for [PhysicsSimulator.DEFAULT_FPS]. */
    val fps: Float? = null
) {
    companion object {
        /**
         * Parses the text of a `.physics3.json` file; [fileName] names it in error messages.
         * @throws Live2DFormatException when the file is malformed
         */
        fun parse(text: String, fileName: String = "physics3.json"): Physics3 {
            val root = Model3Settings.parseObject(text, fileName)
            val meta = root.obj("Meta", fileName)
            val forces = meta?.obj("EffectiveForces", fileName)
            val gravity = forces?.obj("Gravity", fileName)
            val wind = forces?.obj("Wind", fileName)
            val list = root.array("PhysicsSettings", fileName)
                ?: throw Live2DFormatException("$fileName has no PhysicsSettings")
            val settings = list.mapIndexed { s, e ->
                val where = "$fileName: PhysicsSettings[$s]"
                val o = e as? JsonObject ?: throw Live2DFormatException("$where is not an object")
                parseSetting(o, where, fileName)
            }
            return Physics3(
                settings = settings,
                gravityX = gravity?.float("X", fileName) ?: 0f,
                gravityY = gravity?.float("Y", fileName) ?: -1f,
                windX = wind?.float("X", fileName) ?: 0f,
                windY = wind?.float("Y", fileName) ?: 0f,
                fps = meta?.float("Fps", fileName)?.takeIf { it > 0f }
            )
        }

        private fun type(o: JsonObject, where: String, fileName: String): PhysicsValueType =
            when (val t = o.string("Type", fileName) ?: throw Live2DFormatException("$where has no Type")) {
                "X" -> PhysicsValueType.X
                "Y" -> PhysicsValueType.Y
                "Angle" -> PhysicsValueType.ANGLE
                else -> throw Live2DFormatException("$where has unknown Type $t")
            }

        private fun range(o: JsonObject?, key: String, where: String, fileName: String): PhysicsRange {
            val r = o?.obj(key, fileName) ?: throw Live2DFormatException("$where has no Normalization.$key")
            fun v(k: String) = r.float(k, fileName) ?: throw Live2DFormatException("$where: Normalization.$key has no $k")
            return PhysicsRange(v("Minimum"), v("Default"), v("Maximum"))
        }

        private fun parseSetting(o: JsonObject, where: String, fileName: String): PhysicsSetting {
            val vertices = (o.array("Vertices", fileName) ?: throw Live2DFormatException("$where has no Vertices")).mapIndexed { i, e ->
                val v = e as? JsonObject ?: throw Live2DFormatException("$where: Vertices[$i] is not an object")
                val p = v.obj("Position", fileName) ?: throw Live2DFormatException("$where: Vertices[$i] has no Position")
                PhysicsParticle(
                    x = p.float("X", fileName) ?: 0f,
                    y = p.float("Y", fileName) ?: 0f,
                    mobility = (v.float("Mobility", fileName) ?: 1f).coerceIn(0f, 1f),
                    delay = (v.float("Delay", fileName) ?: 1f).takeIf { it > 0f } ?: 1f,
                    acceleration = v.float("Acceleration", fileName) ?: 1f,
                    radius = (v.float("Radius", fileName) ?: 0f).coerceAtLeast(0f)
                )
            }
            if (vertices.size < 2) throw Live2DFormatException("$where needs at least two Vertices, has ${vertices.size}")
            val inputs = o.array("Input", fileName).orEmpty().mapIndexed { i, e ->
                val w = "$where: Input[$i]"
                val v = e as? JsonObject ?: throw Live2DFormatException("$w is not an object")
                val source = v.obj("Source", fileName) ?: throw Live2DFormatException("$w has no Source")
                PhysicsInput(
                    sourceId = source.string("Id", fileName) ?: throw Live2DFormatException("$w has no Source.Id"),
                    weight = v.float("Weight", fileName) ?: 100f,
                    type = type(v, w, fileName),
                    reflect = v.bool("Reflect", fileName) ?: false
                )
            }
            val outputs = o.array("Output", fileName).orEmpty().mapIndexed { i, e ->
                val w = "$where: Output[$i]"
                val v = e as? JsonObject ?: throw Live2DFormatException("$w is not an object")
                val destination = v.obj("Destination", fileName) ?: throw Live2DFormatException("$w has no Destination")
                val index = v.int("VertexIndex", fileName) ?: throw Live2DFormatException("$w has no VertexIndex")
                if (index !in vertices.indices) {
                    throw Live2DFormatException("$w: VertexIndex $index is outside the ${vertices.size} Vertices")
                }
                PhysicsOutput(
                    destinationId = destination.string("Id", fileName) ?: throw Live2DFormatException("$w has no Destination.Id"),
                    vertexIndex = index,
                    scale = v.float("Scale", fileName) ?: 1f,
                    weight = v.float("Weight", fileName) ?: 100f,
                    type = type(v, w, fileName),
                    reflect = v.bool("Reflect", fileName) ?: false
                )
            }
            val normalization = o.obj("Normalization", fileName) ?: throw Live2DFormatException("$where has no Normalization")
            return PhysicsSetting(
                id = o.string("Id", fileName) ?: where.substringAfter(": "),
                inputs = inputs,
                outputs = outputs,
                particles = vertices,
                positionRange = range(normalization, "Position", where, fileName),
                angleRange = range(normalization, "Angle", where, fileName)
            )
        }
    }
}

/**
 * Runs the pendulum chains of a [Physics3] on a [ModelState], so hair and clothes sway.
 *
 * Each chain lives in its own 2-D frame (x sideways, y down the chain). Every [update]:
 * 1. the inputs are read from the state and normalized ([PhysicsRange.normalize]) into a root
 *    translation (position units) and a tilt (degrees, turning the direction gravity and wind pull
 *    in);
 * 2. the chain is advanced in fixed steps of 1/[stepsPerSecond] s: the root follows the inputs,
 *    every other particle is accelerated by gravity and wind (× its acceleration), moves on with
 *    its own time scale (delay), is put back at its radius from the previous particle, and keeps
 *    [PhysicsParticle.mobility] of its velocity per 1/30 s;
 * 3. the outputs read the chain, interpolated between the last two steps, and set their
 *    parameters (clamped to the parameter range): X / Y is the particle's offset from the previous
 *    particle minus its rest offset, Angle the bend (radians) of its segment against the previous
 *    segment (the first against straight down the chain), each × scale, negated when reflected.
 *
 * Inputs are interpolated over the steps of a frame, and steps don't depend on the frame time, so
 * the motion is the same at any frame rate. Until the first update after [reset], the chains hang
 * at rest for the current inputs (no sway when the model appears).
 */
class PhysicsSimulator(
    /** The physics. */
    val physics: Physics3
) {
    /** Simulation steps per second ([Physics3.fps] or [DEFAULT_FPS]). */
    val stepsPerSecond: Float = physics.fps ?: DEFAULT_FPS

    private val step = 1f / stepsPerSecond

    private class Chain(val setting: PhysicsSetting) {
        val n = setting.particles.size
        val x = FloatArray(n)
        val y = FloatArray(n)
        val vx = FloatArray(n)
        val vy = FloatArray(n)
        val prevX = FloatArray(n)
        val prevY = FloatArray(n)
        // Inputs at the end of the previous frame: translation x, y and tilt (radians)
        var inX = 0f
        var inY = 0f
        var inAngle = 0f
        val inputIndex = IntArray(setting.inputs.size) { -1 }
        val outputIndex = IntArray(setting.outputs.size) { -1 }
    }

    private val chains = physics.settings.map { Chain(it) }
    private var boundTo: ModelState? = null
    private var started = false
    private var accumulator = 0f

    /** Forgets the motion; the next [update] starts with every chain at rest. */
    fun reset() {
        started = false
        accumulator = 0f
    }

    /** Advances the chains by [deltaSeconds] and writes the outputs into [state]. */
    fun update(deltaSeconds: Float, state: ModelState) {
        if (boundTo !== state) bind(state)
        if (!started) {
            chains.forEach { c ->
                readInputs(c, state)
                rest(c)
            }
            started = true
            accumulator = 0f
        } else {
            val dt = deltaSeconds.coerceIn(0f, MAX_FRAME_SECONDS)
            val before = accumulator
            accumulator += dt
            // A hair over a whole step counts (frame times rarely add up exactly)
            var steps = ((accumulator + step * STEP_TOLERANCE) / step).toInt()
            accumulator = (accumulator - steps * step).coerceAtLeast(0f)
            if (steps > MAX_STEPS) steps = MAX_STEPS
            chains.forEach { c ->
                val fromX = c.inX
                val fromY = c.inY
                val fromA = c.inAngle
                readInputs(c, state)
                for (s in 1..steps) {
                    // The inputs at the step's time, between the last frame's and this frame's
                    val t = if (dt <= 0f) 1f else ((s * step - before) / dt).coerceIn(0f, 1f)
                    step(c, fromX + (c.inX - fromX) * t, fromY + (c.inY - fromY) * t, fromA + (c.inAngle - fromA) * t)
                }
            }
        }
        val alpha = (accumulator / step).coerceIn(0f, 1f)
        chains.forEach { writeOutputs(it, state, alpha) }
    }

    private fun bind(state: ModelState) {
        chains.forEach { c ->
            c.setting.inputs.forEachIndexed { i, input -> c.inputIndex[i] = state.parameterIndex(input.sourceId) }
            c.setting.outputs.forEachIndexed { i, output -> c.outputIndex[i] = state.parameterIndex(output.destinationId) }
        }
        boundTo = state
        started = false
    }

    private fun readInputs(c: Chain, state: ModelState) {
        var tx = 0f
        var ty = 0f
        var angle = 0f
        c.setting.inputs.forEachIndexed { i, input ->
            val index = c.inputIndex[i]
            if (index < 0) return@forEachIndexed
            val range = if (input.type == PhysicsValueType.ANGLE) c.setting.angleRange else c.setting.positionRange
            var v = range.normalize(state.values[index], state.minimums[index], state.defaults[index], state.maximums[index]) * input.weight / 100f
            if (input.reflect) v = -v
            when (input.type) {
                PhysicsValueType.X -> tx += v
                PhysicsValueType.Y -> ty += v
                PhysicsValueType.ANGLE -> angle += v
            }
        }
        c.inX = tx
        c.inY = ty
        c.inAngle = Math.toRadians(angle.toDouble()).toFloat()
    }

    /** The pull on the chain (chain frame, unit gravity) for tilt [angle] radians. */
    private fun force(angle: Float): Pair<Float, Float> {
        // File forces are y-up; the chain frame is y-down. The tilt turns gravity and wind together.
        val gx = physics.gravityX + physics.windX
        val gy = -(physics.gravityY + physics.windY)
        val c = cos(angle)
        val s = sin(angle)
        return (gx * c - gy * s) to (gx * s + gy * c)
    }

    private fun rest(c: Chain) {
        val p = c.setting.particles
        c.x[0] = p[0].x + c.inX
        c.y[0] = p[0].y + c.inY
        var (fx, fy) = force(c.inAngle)
        val len = sqrt(fx * fx + fy * fy)
        if (len < EPSILON) { fx = 0f; fy = 1f } else { fx /= len; fy /= len }
        for (i in 1 until c.n) {
            c.x[i] = c.x[i - 1] + fx * p[i].radius
            c.y[i] = c.y[i - 1] + fy * p[i].radius
        }
        c.vx.fill(0f)
        c.vy.fill(0f)
        c.x.copyInto(c.prevX)
        c.y.copyInto(c.prevY)
    }

    private fun step(c: Chain, tx: Float, ty: Float, angle: Float) {
        val p = c.setting.particles
        c.x.copyInto(c.prevX)
        c.y.copyInto(c.prevY)
        c.x[0] = p[0].x + tx
        c.y[0] = p[0].y + ty
        val (fx, fy) = force(angle)
        for (i in 1 until c.n) {
            val particle = p[i]
            val h = step * particle.delay
            val g = GRAVITY * particle.acceleration
            c.vx[i] += fx * g * h
            c.vy[i] += fy * g * h
            var nx = c.x[i] + c.vx[i] * h
            var ny = c.y[i] + c.vy[i] * h
            // Keep the radius from the previous particle
            var dx = nx - c.x[i - 1]
            var dy = ny - c.y[i - 1]
            val len = sqrt(dx * dx + dy * dy)
            if (len < EPSILON) { dx = 0f; dy = 1f } else { dx /= len; dy /= len }
            nx = c.x[i - 1] + dx * particle.radius
            ny = c.y[i - 1] + dy * particle.radius
            val damping = particle.mobility.toDouble().pow((h * 30f).toDouble()).toFloat()
            c.vx[i] = (nx - c.x[i]) / h * damping
            c.vy[i] = (ny - c.y[i]) / h * damping
            c.x[i] = nx
            c.y[i] = ny
        }
    }

    private fun writeOutputs(c: Chain, state: ModelState, alpha: Float) {
        val p = c.setting.particles
        fun px(i: Int) = c.prevX[i] + (c.x[i] - c.prevX[i]) * alpha
        fun py(i: Int) = c.prevY[i] + (c.y[i] - c.prevY[i]) * alpha
        c.setting.outputs.forEachIndexed { o, output ->
            val index = c.outputIndex[o]
            if (index < 0) return@forEachIndexed
            val i = output.vertexIndex
            val raw = when {
                i == 0 && output.type == PhysicsValueType.X -> px(0) - p[0].x
                i == 0 && output.type == PhysicsValueType.Y -> py(0) - p[0].y
                i == 0 -> 0f
                output.type == PhysicsValueType.X -> px(i) - px(i - 1)
                output.type == PhysicsValueType.Y -> py(i) - py(i - 1) - p[i].radius
                else -> {
                    val (ax, ay) = if (i == 1) 0f to 1f else (px(i - 1) - px(i - 2)) to (py(i - 1) - py(i - 2))
                    val bx = px(i) - px(i - 1)
                    val by = py(i) - py(i - 1)
                    // Signed angle from a to b, positive counter-clockwise
                    atan2(ax * by - ay * bx, ax * bx + ay * by)
                }
            }
            var value = raw * output.scale
            if (output.reflect) value = -value
            state.setValue(index, value, output.weight / 100f)
        }
    }

    companion object {
        /** Steps per second when the file gives no `Meta.Fps`. */
        const val DEFAULT_FPS = 60f

        /** Acceleration of unit gravity, position units per second². */
        const val GRAVITY = 400f

        /** Longest frame simulated; longer frames are cut short. */
        const val MAX_FRAME_SECONDS = 0.5f

        private const val MAX_STEPS = 240
        private const val EPSILON = 1e-6f
        private const val STEP_TOLERANCE = 1e-3f
    }
}
