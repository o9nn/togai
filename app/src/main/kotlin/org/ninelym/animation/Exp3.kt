package org.ninelym.animation

import kotlinx.serialization.json.JsonObject

/** How an expression combines its value with a parameter's current value. */
enum class ExpressionBlend {
    /** current + value. */
    ADD,
    /** current × value. */
    MULTIPLY,
    /** value replaces current. */
    OVERWRITE
}

/** One parameter setting of an expression. */
data class ExpressionParameter(
    /** Parameter id. */
    val id: String,
    /** Value to add, multiply by, or set. */
    val value: Float,
    /** How [value] is applied. */
    val blend: ExpressionBlend
)

/**
 * A `.exp3.json` expression: parameter offsets, factors or values that are applied on top of the
 * motions every frame, faded in and out ([ExpressionPlayer]).
 */
data class Exp3(
    /** Fade-in time, seconds. */
    val fadeInSeconds: Float,
    /** Fade-out time, seconds. */
    val fadeOutSeconds: Float,
    /** The parameter settings. */
    val parameters: List<ExpressionParameter>
) {
    /**
     * Applies the expression to [state] with strength [weight] (0-1): Add moves by value × weight,
     * Multiply scales by 1 + (value − 1) × weight, Overwrite moves toward value by weight.
     */
    fun apply(state: ModelState, weight: Float) {
        if (weight <= 0f) return
        for (p in parameters) {
            val index = state.parameterIndex(p.id)
            if (index < 0) continue
            when (p.blend) {
                ExpressionBlend.ADD -> state.addValue(index, p.value, weight)
                ExpressionBlend.MULTIPLY -> state.multiplyValue(index, p.value, weight)
                ExpressionBlend.OVERWRITE -> state.setValue(index, p.value, weight)
            }
        }
    }

    companion object {
        /** Fade time when the file gives none, seconds. */
        const val DEFAULT_FADE_SECONDS = 1f

        /**
         * Parses the text of a `.exp3.json` file; [fileName] names it in error messages.
         * @throws Live2DFormatException when the file is malformed
         */
        fun parse(text: String, fileName: String = "exp3.json"): Exp3 {
            val root = Model3Settings.parseObject(text, fileName)
            val parameters = root.array("Parameters", fileName).orEmpty().mapIndexed { i, e ->
                val o = e as? JsonObject ?: throw Live2DFormatException("$fileName: Parameters[$i] is not an object")
                val blend = when (val b = o.string("Blend", fileName) ?: "Add") {
                    "Add" -> ExpressionBlend.ADD
                    "Multiply" -> ExpressionBlend.MULTIPLY
                    "Overwrite" -> ExpressionBlend.OVERWRITE
                    else -> throw Live2DFormatException("$fileName: Parameters[$i] has unknown blend $b")
                }
                ExpressionParameter(
                    id = o.string("Id", fileName) ?: throw Live2DFormatException("$fileName: Parameters[$i] has no Id"),
                    value = o.float("Value", fileName) ?: throw Live2DFormatException("$fileName: Parameters[$i] has no Value"),
                    blend = blend
                )
            }
            return Exp3(
                fadeInSeconds = root.float("FadeInTime", fileName)?.takeIf { it >= 0f } ?: DEFAULT_FADE_SECONDS,
                fadeOutSeconds = root.float("FadeOutTime", fileName)?.takeIf { it >= 0f } ?: DEFAULT_FADE_SECONDS,
                parameters = parameters
            )
        }
    }
}

/**
 * Shows one expression at a time: a new expression fades in over its fade-in time while the
 * previous ones fade out over their fade-out time; [clear] fades everything out.
 */
class ExpressionPlayer {

    private class Entry(val name: String, val expression: Exp3, val startTime: Float) {
        var fadeOutStart = Float.NaN
    }

    private val entries = ArrayList<Entry>()

    /** Name of the expression fading in or shown, or null. */
    val currentName: String? get() = entries.lastOrNull { it.fadeOutStart.isNaN() }?.name

    /** Shows [expression] (named [name]) from time [now], fading out the current one. */
    fun set(name: String, expression: Exp3, now: Float) {
        clear(now)
        entries += Entry(name, expression, now)
    }

    /** Fades out every expression from [now]. */
    fun clear(now: Float) {
        entries.forEach { if (it.fadeOutStart.isNaN()) it.fadeOutStart = now }
    }

    /** Applies the expressions at time [now] to [state], oldest first, and drops faded-out ones. */
    fun update(now: Float, state: ModelState) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val w = weight(entry, now)
            if (!entry.fadeOutStart.isNaN() && w <= 0f) {
                iterator.remove()
                continue
            }
            entry.expression.apply(state, w)
        }
    }

    /** Current strength (0-1) of expression [name], 0 when it isn't shown. */
    fun weightOf(name: String, now: Float): Float = entries.filter { it.name == name }.maxOfOrNull { weight(it, now) } ?: 0f

    private fun weight(entry: Entry, now: Float): Float {
        val fadeIn = entry.expression.fadeInSeconds
        val inWeight = if (fadeIn <= 0f) 1f else Motion3.easeSine((now - entry.startTime) / fadeIn)
        if (entry.fadeOutStart.isNaN()) return inWeight
        val fadeOut = entry.expression.fadeOutSeconds
        val outWeight = if (fadeOut <= 0f) 0f else 1f - Motion3.easeSine((now - entry.fadeOutStart) / fadeOut)
        return inWeight * outWeight
    }
}
