package org.ninelym.animation

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Automatic eye blinking: eyes stay open for a random interval (uniform between half and one and a
 * half [meanIntervalSeconds]), then close linearly over [closingSeconds], stay shut for
 * [closedSeconds] and open over [openingSeconds].
 *
 * [update] returns the openness (1 open, 0 shut); [apply] multiplies the model's `EyeBlink`
 * parameters by it, so eye shapes set by motions or expressions (e.g. a smile's half-closed eyes)
 * are kept while blinking.
 */
class EyeBlink(
    /** Average time between blinks, seconds. */
    val meanIntervalSeconds: Float = 4f,
    /** Closing time, seconds. */
    val closingSeconds: Float = 0.1f,
    /** Time the eyes stay shut, seconds. */
    val closedSeconds: Float = 0.05f,
    /** Opening time, seconds. */
    val openingSeconds: Float = 0.15f,
    private val random: Random = Random.Default
) {
    /** Phase of the blink cycle. */
    enum class Phase {
        /** Eyes open, waiting for the next blink. */
        OPEN,
        /** Closing. */
        CLOSING,
        /** Shut. */
        CLOSED,
        /** Opening. */
        OPENING
    }

    /** Current phase. */
    var phase: Phase = Phase.OPEN
        private set

    private var phaseStart = 0f
    private var nextBlinkAt = Float.NaN

    /** Time the next blink starts (seconds on the update clock), once scheduled. */
    val nextBlinkTime: Float get() = nextBlinkAt

    /** Advances to time [now] (seconds) and returns the eye openness, 0-1. */
    fun update(now: Float): Float {
        if (nextBlinkAt.isNaN()) nextBlinkAt = now + nextInterval()
        while (true) {
            val elapsed = now - phaseStart
            when (phase) {
                Phase.OPEN -> {
                    if (now < nextBlinkAt) return 1f
                    phase = Phase.CLOSING; phaseStart = nextBlinkAt
                }
                Phase.CLOSING -> {
                    if (elapsed < closingSeconds) return 1f - elapsed / closingSeconds
                    phase = Phase.CLOSED; phaseStart += closingSeconds
                }
                Phase.CLOSED -> {
                    if (elapsed < closedSeconds) return 0f
                    phase = Phase.OPENING; phaseStart += closedSeconds
                }
                Phase.OPENING -> {
                    if (elapsed < openingSeconds) return elapsed / openingSeconds
                    phase = Phase.OPEN; phaseStart += openingSeconds
                    nextBlinkAt = phaseStart + nextInterval()
                }
            }
        }
    }

    /** Multiplies each of [parameterIds] in [state] by the openness at [now]. */
    fun apply(now: Float, state: ModelState, parameterIds: List<String>) {
        val openness = update(now)
        for (id in parameterIds) state.multiplyValue(state.parameterIndex(id), openness)
    }

    private fun nextInterval(): Float = meanIntervalSeconds * (0.5f + random.nextFloat())
}

/**
 * Breathing: moves the standard `ParamBreath` parameter (when the model has it) through a sine
 * wave between 0 and 1 with period [periodSeconds].
 */
class Breath(
    /** One breath, seconds. */
    val periodSeconds: Float = 3.2f,
    /** Parameter animated. */
    val parameterId: String = CubismParameters.PARAM_BREATH
) {
    /** Sets the breath parameter for time [now]. */
    fun apply(now: Float, state: ModelState) {
        val index = state.parameterIndex(parameterId)
        if (index < 0) return
        state.setValue(index, 0.5f + 0.5f * sin(2f * PI.toFloat() * now / periodSeconds))
    }
}

/**
 * Lip sync: adds the speech level (0 silent – 1 loudest, e.g. the measured TTS output level or
 * text-timed mouth shapes) times [gain] to the model's `LipSync` parameters.
 */
class LipSync(
    /** Scale of the level. */
    var gain: Float = 1f
) {
    /** Current level, 0-1. */
    var level: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    /** Adds the level to each of [parameterIds] in [state]. */
    fun apply(state: ModelState, parameterIds: List<String>) {
        if (level <= 0f) return
        for (id in parameterIds) state.addValue(state.parameterIndex(id), level * gain)
    }
}

/** Hit testing against a drawable's vertex bounds in model space. */
object HitTesting {
    /**
     * Bounds (minX, minY, maxX, maxY) of [count] vertices starting at vertex [first] of the packed
     * x,y array [positions], or null when there are none.
     */
    fun bounds(positions: FloatArray, first: Int, count: Int): FloatArray? {
        if (count <= 0) return null
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (v in first until first + count) {
            val x = positions[v * 2]
            val y = positions[v * 2 + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    /** True when model-space point ([x], [y]) is inside the bounds of those vertices. */
    fun contains(positions: FloatArray, first: Int, count: Int, x: Float, y: Float): Boolean {
        val b = bounds(positions, first, count) ?: return false
        return x >= b[0] && x <= b[2] && y >= b[1] && y <= b[3]
    }
}

/** Standard Cubism parameter ids (the defaults of the Cubism Editor's model template). */
object CubismParameters {
    /** Head turn left/right. */
    const val PARAM_ANGLE_X = "ParamAngleX"
    /** Head tilt up/down. */
    const val PARAM_ANGLE_Y = "ParamAngleY"
    /** Head roll. */
    const val PARAM_ANGLE_Z = "ParamAngleZ"
    /** Body turn. */
    const val PARAM_BODY_ANGLE_X = "ParamBodyAngleX"
    /** Body tilt. */
    const val PARAM_BODY_ANGLE_Y = "ParamBodyAngleY"
    /** Body roll. */
    const val PARAM_BODY_ANGLE_Z = "ParamBodyAngleZ"
    /** Left eye openness. */
    const val PARAM_EYE_L_OPEN = "ParamEyeLOpen"
    /** Right eye openness. */
    const val PARAM_EYE_R_OPEN = "ParamEyeROpen"
    /** Gaze left/right. */
    const val PARAM_EYE_BALL_X = "ParamEyeBallX"
    /** Gaze up/down. */
    const val PARAM_EYE_BALL_Y = "ParamEyeBallY"
    /** Left brow height. */
    const val PARAM_BROW_L_Y = "ParamBrowLY"
    /** Right brow height. */
    const val PARAM_BROW_R_Y = "ParamBrowRY"
    /** Mouth opening. */
    const val PARAM_MOUTH_OPEN_Y = "ParamMouthOpenY"
    /** Mouth shape (smile/frown). */
    const val PARAM_MOUTH_FORM = "ParamMouthForm"
    /** Breathing. */
    const val PARAM_BREATH = "ParamBreath"
}
