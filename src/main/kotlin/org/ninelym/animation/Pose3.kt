package org.ninelym.animation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One part of a pose group and the parts that follow its opacity. */
data class PosePart(
    /** Part id; the parameter with the same id selects it (value > 0.001 = shown). */
    val id: String,
    /** Parts whose opacity is set to this part's. */
    val links: List<String> = emptyList()
)

/**
 * A `.pose3.json` pose: groups of mutually exclusive parts (e.g. arm A / arm B), of which one is
 * shown at a time. The shown part is the first one whose same-named parameter is above 0.001
 * (Cubism's convention); it fades in over [fadeInSeconds] while the others fade out, never letting
 * more than [MAX_SEE_THROUGH] of the background show through during the cross-fade.
 */
class Pose3(
    /** Cross-fade time, seconds. */
    val fadeInSeconds: Float,
    /** The groups. */
    val groups: List<List<PosePart>>
) {
    private val visible = IntArray(groups.size)
    private var initialized = false

    /** Shows the first part of every group and hides the others. */
    fun reset(state: ModelState) {
        groups.forEachIndexed { g, parts ->
            visible[g] = 0
            parts.forEachIndexed { i, part -> setOpacity(state, part, if (i == 0) 1f else 0f) }
        }
        initialized = true
    }

    /** Advances the cross-fades by [deltaSeconds] and writes the part opacities into [state]. */
    fun update(deltaSeconds: Float, state: ModelState) {
        if (!initialized) reset(state)
        groups.forEachIndexed { g, parts ->
            val selected = parts.indexOfFirst { (state.value(it.id) ?: 0f) > 0.001f }
            if (selected >= 0) visible[g] = selected
            val shown = parts[visible[g]]
            val shownIndex = state.partIndex(shown.id)
            val current = if (shownIndex >= 0) state.partOpacities[shownIndex] else 1f
            val shownOpacity = if (fadeInSeconds <= 0f) 1f else (current + deltaSeconds / fadeInSeconds).coerceAtMost(1f)
            var others = 1f - shownOpacity
            val seeThrough = (1f - others) * (1f - shownOpacity)
            if (seeThrough > MAX_SEE_THROUGH && shownOpacity < 1f) others = 1f - MAX_SEE_THROUGH / (1f - shownOpacity)
            others = others.coerceIn(0f, 1f)
            parts.forEachIndexed { i, part ->
                if (i == visible[g]) {
                    setOpacity(state, part, shownOpacity)
                } else {
                    val index = state.partIndex(part.id)
                    val now = if (index >= 0) state.partOpacities[index] else 0f
                    setOpacity(state, part, minOf(now, others))
                }
            }
        }
    }

    private fun setOpacity(state: ModelState, part: PosePart, opacity: Float) {
        state.setPartOpacity(state.partIndex(part.id), opacity)
        part.links.forEach { state.setPartOpacity(state.partIndex(it), opacity) }
    }

    companion object {
        /** Largest share of the background that may show through a cross-fade. */
        const val MAX_SEE_THROUGH = 0.15f

        /** Default cross-fade time, seconds. */
        const val DEFAULT_FADE_SECONDS = 0.5f

        /**
         * Parses the text of a `.pose3.json` file; [fileName] names it in error messages.
         * @throws Live2DFormatException when the file is malformed
         */
        fun parse(text: String, fileName: String = "pose3.json"): Pose3 {
            val root = Model3Settings.parseObject(text, fileName)
            val groups = root.array("Groups", fileName).orEmpty().mapIndexed { g, e ->
                val list = e as? JsonArray ?: throw Live2DFormatException("$fileName: Groups[$g] is not a list")
                list.mapIndexed { i, p ->
                    val o = p as? JsonObject ?: throw Live2DFormatException("$fileName: Groups[$g][$i] is not an object")
                    PosePart(
                        id = o.string("Id", fileName) ?: throw Live2DFormatException("$fileName: Groups[$g][$i] has no Id"),
                        links = o.array("Link", fileName).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                    )
                }
            }.filter { it.isNotEmpty() }
            return Pose3(root.float("FadeInTime", fileName)?.takeIf { it >= 0f } ?: DEFAULT_FADE_SECONDS, groups)
        }
    }
}
