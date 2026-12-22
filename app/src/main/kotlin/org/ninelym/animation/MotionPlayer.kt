package org.ninelym.animation

/** How important a motion request is; a playing motion is only replaced by a more important one. */
enum class MotionPriority(
    /** Numeric level (higher wins). */
    val value: Int
) {
    /** No motion. Requests with this priority are never started. */
    NONE(0),
    /** Idle motions: played whenever nothing else plays. */
    IDLE(1),
    /** Ordinary motions (reactions, gestures). */
    NORMAL(2),
    /** Always starts, replacing whatever plays. */
    FORCE(3)
}

/**
 * Plays [Motion3] motions on a [ModelState] with fades and priorities.
 *
 * - [start] accepts a motion when its priority is [MotionPriority.FORCE] or higher than every
 *   motion currently playing; the motions it replaces fade out over their fade-out time while the
 *   new one fades in (sine easing).
 * - Non-looping motions end after their duration, fading out over their last fade-out seconds;
 *   looping motions repeat until replaced or [stopAll].
 * - Parameter curves move parameters toward the curve value by the fade weight (curves may carry
 *   their own fade times); part-opacity curves set the part opacity directly; `Model` curves drive
 *   the model's `EyeBlink` / `LipSync` parameter groups (those parameters the motion doesn't animate
 *   itself) and the model `Opacity`.
 */
class MotionPlayer {

    private class Entry(
        val name: String,
        val motion: Motion3,
        val priority: MotionPriority,
        val startTime: Float,
        val fadeIn: Float,
        val fadeOut: Float
    ) {
        var endTime: Float = if (motion.loop) Float.POSITIVE_INFINITY else startTime + motion.duration
        var superseded = false
        var lastLocalTime = -1f
    }

    private val entries = ArrayList<Entry>()

    /** True when no motion is playing. */
    val isFinished: Boolean get() = entries.isEmpty()

    /** Priority of the motion that currently has control ([MotionPriority.NONE] when none). */
    val currentPriority: MotionPriority
        get() = entries.filter { !it.superseded }.maxByOrNull { it.priority.value }?.priority ?: MotionPriority.NONE

    /** Name of the motion that currently has control, or null. */
    val currentMotionName: String? get() = entries.lastOrNull { !it.superseded }?.name

    /**
     * Starts [motion] at time [now] (seconds on the caller's clock) if [priority] allows it (see the
     * class description). [fadeInSeconds]/[fadeOutSeconds] override the motion's own fades (the
     * model settings can set them per motion). Returns whether the motion started.
     */
    fun start(
        motion: Motion3,
        priority: MotionPriority,
        now: Float,
        name: String = "",
        fadeInSeconds: Float? = null,
        fadeOutSeconds: Float? = null
    ): Boolean {
        if (priority == MotionPriority.NONE) return false
        if (priority != MotionPriority.FORCE && priority.value <= currentPriority.value) return false
        stopAll(now)
        entries += Entry(
            name, motion, priority, now,
            fadeIn = (fadeInSeconds ?: motion.fadeInSeconds).coerceAtLeast(0f),
            fadeOut = (fadeOutSeconds ?: motion.fadeOutSeconds).coerceAtLeast(0f)
        )
        return true
    }

    /** Fades out every playing motion from [now] over its fade-out time. */
    fun stopAll(now: Float) {
        for (entry in entries) {
            if (entry.superseded) continue
            entry.superseded = true
            entry.endTime = minOf(entry.endTime, now + entry.fadeOut)
        }
    }

    /**
     * Applies the playing motions at time [now] to [state]. [eyeBlinkIds] and [lipSyncIds] are the
     * model's parameter groups driven by `Model` curves. Returns the user-data events whose time
     * was passed since the previous update, in order.
     */
    fun update(now: Float, state: ModelState, eyeBlinkIds: List<String> = emptyList(), lipSyncIds: List<String> = emptyList()): List<MotionEvent> {
        val events = ArrayList<MotionEvent>()
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val local = (now - entry.startTime).coerceAtLeast(0f)
            val motion = entry.motion
            val time = if (motion.loop && motion.duration > 0f) local % motion.duration else minOf(local, motion.duration)
            val fadeInWeight = fade(local, entry.fadeIn)
            val fadeOutWeight = if (entry.endTime.isInfinite()) 1f else fade(entry.endTime - now, entry.fadeOut)
            val weight = fadeInWeight * fadeOutWeight
            val driven = HashSet<String>()
            for (curve in motion.curves) {
                if (curve.target == MotionTarget.PARAMETER) driven += curve.id
            }
            for (curve in motion.curves) {
                val value = motion.valueAt(curve, time)
                when (curve.target) {
                    MotionTarget.PARAMETER -> {
                        val inWeight = curve.fadeInSeconds?.let { fade(local, it) } ?: fadeInWeight
                        val outWeight = curve.fadeOutSeconds?.let { if (entry.endTime.isInfinite()) 1f else fade(entry.endTime - now, it) }
                            ?: fadeOutWeight
                        state.setValue(state.parameterIndex(curve.id), value, inWeight * outWeight)
                    }
                    MotionTarget.PART_OPACITY -> state.setPartOpacity(state.partIndex(curve.id), value)
                    MotionTarget.MODEL -> when (curve.id) {
                        "EyeBlink" -> eyeBlinkIds.filter { it !in driven }.forEach { state.setValue(state.parameterIndex(it), value, weight) }
                        "LipSync" -> lipSyncIds.filter { it !in driven }.forEach { state.setValue(state.parameterIndex(it), value, weight) }
                        "Opacity" -> state.opacity = (state.opacity + (value - state.opacity) * weight).coerceIn(0f, 1f)
                    }
                }
            }
            // Events between the previous and this update (handles the wrap of a looping motion)
            val previous = entry.lastLocalTime
            if (motion.events.isNotEmpty()) {
                for (event in motion.events) {
                    val fired = if (previous < 0f) {
                        event.time <= time
                    } else if (motion.loop && motion.duration > 0f && local - previous >= 0f) {
                        val prevTime = previous % motion.duration
                        if (time >= prevTime) event.time > prevTime && event.time <= time else event.time > prevTime || event.time <= time
                    } else {
                        event.time > minOf(previous, motion.duration) && event.time <= time
                    }
                    if (fired) events += event
                }
            }
            entry.lastLocalTime = local
            if (now >= entry.endTime) iterator.remove()
        }
        return events
    }

    private fun fade(elapsed: Float, length: Float): Float =
        if (length <= 0f) (if (elapsed >= 0f) 1f else 0f) else Motion3.easeSine(elapsed / length)
}
