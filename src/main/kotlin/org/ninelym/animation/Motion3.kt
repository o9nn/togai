package org.ninelym.animation

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import kotlin.math.PI
import kotlin.math.cos

/** What a motion curve animates. */
enum class MotionTarget {
    /** A model parameter (curve id = parameter id). */
    PARAMETER,
    /** A part's opacity (curve id = part id). */
    PART_OPACITY,
    /** A model-wide value: curve id `EyeBlink`, `LipSync` or `Opacity`. */
    MODEL
}

/** Interpolation between two points of a motion curve. */
enum class SegmentType {
    /** Straight line between the points. */
    LINEAR,
    /** Cubic Bézier curve with two control points. */
    BEZIER,
    /** Holds the first point's value until the second point's time. */
    STEPPED,
    /** Jumps to the second point's value right after the first point's time. */
    INVERSE_STEPPED
}

/**
 * One segment of a motion curve, from ([startTime], [startValue]) to ([endTime], [endValue]); a
 * Bézier segment also has its control points ([c1Time], [c1Value]) and ([c2Time], [c2Value]).
 */
data class MotionSegment(
    /** Interpolation. */
    val type: SegmentType,
    /** Time of the first point, seconds. */
    val startTime: Float,
    /** Value of the first point. */
    val startValue: Float,
    /** Time of the last point, seconds. */
    val endTime: Float,
    /** Value of the last point. */
    val endValue: Float,
    /** First control point time (Bézier only). */
    val c1Time: Float = 0f,
    /** First control point value (Bézier only). */
    val c1Value: Float = 0f,
    /** Second control point time (Bézier only). */
    val c2Time: Float = 0f,
    /** Second control point value (Bézier only). */
    val c2Value: Float = 0f
)

/** One animated value of a motion. */
data class MotionCurve(
    /** What the curve animates. */
    val target: MotionTarget,
    /** Parameter id, part id, or model value name (see [MotionTarget]). */
    val id: String,
    /** The curve's segments in time order; empty for a constant curve. */
    val segments: List<MotionSegment>,
    /** Value of a curve made of a single point (no segments). */
    val constantValue: Float = 0f,
    /** Curve-specific fade-in time overriding the motion's, seconds; null to use the motion's. */
    val fadeInSeconds: Float? = null,
    /** Curve-specific fade-out time overriding the motion's, seconds; null to use the motion's. */
    val fadeOutSeconds: Float? = null
)

/** A user-data event of a motion: a text that fires at [time]. */
data class MotionEvent(
    /** Time, seconds. */
    val time: Float,
    /** Text of the event. */
    val value: String
)

/**
 * A `.motion3.json` motion: curves over time for parameters, part opacities and model values.
 *
 * [valueAt] evaluates one curve; [MotionPlayer] plays motions with fades and priorities.
 */
data class Motion3(
    /** Length of the motion, seconds. */
    val duration: Float,
    /** Whether the motion repeats. */
    val loop: Boolean,
    /** Frame rate the motion was authored at (informational). */
    val fps: Float,
    /**
     * When true (the usual case) Bézier control points never extend past their segment's ends, and
     * the curve is evaluated with the time fraction as the Bézier parameter; when false the
     * Bézier's time polynomial is solved for the requested time.
     */
    val areBeziersRestricted: Boolean,
    /** Default fade-in, seconds. */
    val fadeInSeconds: Float,
    /** Default fade-out, seconds. */
    val fadeOutSeconds: Float,
    /** The curves. */
    val curves: List<MotionCurve>,
    /** User-data events. */
    val events: List<MotionEvent> = emptyList()
) {
    /** Value of [curve] at [time] seconds into the motion (before looping is applied). */
    fun valueAt(curve: MotionCurve, time: Float): Float = evaluate(curve, time, areBeziersRestricted)

    companion object {
        /** Fade time used when neither the model settings nor the motion give one, seconds. */
        const val DEFAULT_FADE_SECONDS = 1f

        /**
         * Parses the text of a `.motion3.json` file; [fileName] names it in error messages.
         * @throws Live2DFormatException when the file is malformed
         */
        fun parse(text: String, fileName: String = "motion3.json"): Motion3 {
            val root = Model3Settings.parseObject(text, fileName)
            val meta = root.obj("Meta", fileName) ?: throw Live2DFormatException("$fileName has no Meta")
            val duration = meta.float("Duration", fileName) ?: throw Live2DFormatException("$fileName: Meta.Duration is missing")
            val restricted = meta.bool("AreBeziersRestricted", fileName) ?: false
            val curves = root.array("Curves", fileName).orEmpty().mapIndexed { i, e ->
                val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: Curves[$i] is not an object")
                val target = when (val t = o.string("Target", fileName)) {
                    "Parameter" -> MotionTarget.PARAMETER
                    "PartOpacity" -> MotionTarget.PART_OPACITY
                    "Model" -> MotionTarget.MODEL
                    else -> throw Live2DFormatException("$fileName: Curves[$i] has unknown target $t")
                }
                val id = o.string("Id", fileName) ?: throw Live2DFormatException("$fileName: Curves[$i] has no Id")
                val points = (o.array("Segments", fileName) ?: throw Live2DFormatException("$fileName: curve $id has no Segments"))
                    .map { (it as? JsonPrimitive)?.floatOrNull ?: throw Live2DFormatException("$fileName: curve $id has a non-numeric segment value") }
                val (segments, constant) = decodeSegments(points, "$fileName: curve $id")
                MotionCurve(target, id, segments, constant, o.float("FadeInTime", fileName), o.float("FadeOutTime", fileName))
            }
            val events = root.array("UserData", fileName).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                MotionEvent(o.float("Time", fileName) ?: 0f, o.string("Value", fileName) ?: "")
            }
            return Motion3(
                duration = duration,
                loop = meta.bool("Loop", fileName) ?: false,
                fps = meta.float("Fps", fileName) ?: 30f,
                areBeziersRestricted = restricted,
                fadeInSeconds = meta.float("FadeInTime", fileName)?.takeIf { it >= 0f } ?: DEFAULT_FADE_SECONDS,
                fadeOutSeconds = meta.float("FadeOutTime", fileName)?.takeIf { it >= 0f } ?: DEFAULT_FADE_SECONDS,
                curves = curves,
                events = events
            )
        }

        /** Decodes the flat `Segments` list: first point, then (type, points…) per segment. */
        internal fun decodeSegments(points: List<Float>, where: String): Pair<List<MotionSegment>, Float> {
            if (points.size < 2) throw Live2DFormatException("$where: Segments needs at least one point")
            var time = points[0]
            var value = points[1]
            var i = 2
            val segments = ArrayList<MotionSegment>()
            while (i < points.size) {
                val code = points[i].toInt()
                fun need(n: Int) {
                    if (i + n >= points.size) throw Live2DFormatException("$where: segment at position $i is truncated")
                }
                val segment = when (code) {
                    0, 2, 3 -> {
                        need(2)
                        val type = when (code) { 0 -> SegmentType.LINEAR; 2 -> SegmentType.STEPPED; else -> SegmentType.INVERSE_STEPPED }
                        MotionSegment(type, time, value, points[i + 1], points[i + 2]).also { i += 3 }
                    }
                    1 -> {
                        need(6)
                        MotionSegment(
                            SegmentType.BEZIER, time, value, points[i + 5], points[i + 6],
                            c1Time = points[i + 1], c1Value = points[i + 2], c2Time = points[i + 3], c2Value = points[i + 4]
                        ).also { i += 7 }
                    }
                    else -> throw Live2DFormatException("$where: unknown segment type $code at position $i")
                }
                segments += segment
                time = segment.endTime
                value = segment.endValue
            }
            return segments to points[1]
        }

        /** Evaluates [curve] at [time]; before the first point / after the last point it holds the end values. */
        fun evaluate(curve: MotionCurve, time: Float, beziersRestricted: Boolean): Float {
            val segments = curve.segments
            if (segments.isEmpty()) return curve.constantValue
            if (time <= segments[0].startTime) return segments[0].startValue
            val last = segments[segments.size - 1]
            if (time >= last.endTime) return last.endValue
            // Binary search for the segment whose [startTime, endTime) contains time
            var lo = 0
            var hi = segments.size - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (segments[mid].endTime <= time) lo = mid + 1 else hi = mid
            }
            return evaluateSegment(segments[lo], time, beziersRestricted)
        }

        /** Value of [segment] at [time] (inside the segment). */
        fun evaluateSegment(segment: MotionSegment, time: Float, beziersRestricted: Boolean): Float {
            val span = segment.endTime - segment.startTime
            val fraction = if (span <= 0f) 1f else ((time - segment.startTime) / span).coerceIn(0f, 1f)
            return when (segment.type) {
                SegmentType.LINEAR -> segment.startValue + (segment.endValue - segment.startValue) * fraction
                SegmentType.STEPPED -> if (time < segment.endTime) segment.startValue else segment.endValue
                SegmentType.INVERSE_STEPPED -> if (time > segment.startTime) segment.endValue else segment.startValue
                SegmentType.BEZIER -> {
                    val s = if (beziersRestricted) fraction else bezierParameterForTime(segment, time)
                    cubic(segment.startValue, segment.c1Value, segment.c2Value, segment.endValue, s)
                }
            }
        }

        /**
         * Bézier parameter s in [0, 1] whose time component equals [time]: the root of the cubic
         * time polynomial, found by bisection (the polynomial goes from startTime at 0 to endTime at
         * 1, so a root exists in between).
         */
        internal fun bezierParameterForTime(segment: MotionSegment, time: Float): Float {
            var lo = 0.0
            var hi = 1.0
            val t0 = segment.startTime.toDouble()
            val t1 = segment.c1Time.toDouble()
            val t2 = segment.c2Time.toDouble()
            val t3 = segment.endTime.toDouble()
            val target = time.toDouble()
            fun x(s: Double): Double {
                val u = 1 - s
                return u * u * u * t0 + 3 * u * u * s * t1 + 3 * u * s * s * t2 + s * s * s * t3
            }
            val rising = x(1.0) >= x(0.0)
            repeat(48) {
                val mid = (lo + hi) / 2
                val below = x(mid) < target
                if (below == rising) lo = mid else hi = mid
            }
            return ((lo + hi) / 2).toFloat()
        }

        private fun cubic(p0: Float, p1: Float, p2: Float, p3: Float, s: Float): Float {
            val u = 1f - s
            return u * u * u * p0 + 3f * u * u * s * p1 + 3f * u * s * s * p2 + s * s * s * p3
        }

        /** Sine ease from 0 to 1 over [x] in [0, 1] (clamped), the shape of motion fades. */
        fun easeSine(x: Float): Float = when {
            x <= 0f -> 0f
            x >= 1f -> 1f
            else -> (0.5f - 0.5f * cos(x * PI.toFloat()))
        }
    }
}

