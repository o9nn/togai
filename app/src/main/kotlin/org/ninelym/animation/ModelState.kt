package org.ninelym.animation

/**
 * The animatable state of a Live2D model: its parameter values and part opacities, with the
 * parameters' ranges and defaults as the `.moc3` file declares them.
 *
 * Animation code (motions, expressions, eye blink, lip sync, pose, physics) reads and writes this
 * object; [CubismCoreModel] copies it into the native model before each deformation. It is plain
 * Kotlin, so the animation code is tested on the JVM without the native library.
 *
 * Values written through [setValue], [addValue] and [multiplyValue] are clamped to the parameter's
 * range. [saveParameters] / [loadParameters] implement the usual frame structure: motions write
 * into the saved values (so a pose a motion leaves persists), while expressions, blinking and lip
 * sync are added on top every frame and are not saved.
 */
class ModelState(
    /** Parameter ids, in the model's parameter order. */
    val parameterIds: List<String>,
    /** Minimum value of each parameter. */
    val minimums: FloatArray,
    /** Maximum value of each parameter. */
    val maximums: FloatArray,
    /** Default value of each parameter. */
    val defaults: FloatArray,
    /** Part ids, in the model's part order. */
    val partIds: List<String>
) {
    init {
        require(minimums.size == parameterIds.size && maximums.size == parameterIds.size && defaults.size == parameterIds.size) {
            "Parameter ranges must have one entry per parameter id"
        }
    }

    private val parameterIndex = parameterIds.withIndex().associate { it.value to it.index }
    private val partIndex = partIds.withIndex().associate { it.value to it.index }

    /** Current parameter values (start at [defaults]). */
    val values: FloatArray = defaults.copyOf()

    /** Values saved by [saveParameters]. */
    private val saved: FloatArray = defaults.copyOf()

    /** Current part opacities, 0-1 (start at 1). */
    val partOpacities: FloatArray = FloatArray(partIds.size) { 1f }

    /** Opacity of the whole model, 0-1 (motions can animate it with a `Model`/`Opacity` curve). */
    var opacity: Float = 1f

    /** Number of parameters. */
    val parameterCount: Int get() = parameterIds.size

    /** Index of parameter [id], or -1 when the model has no such parameter. */
    fun parameterIndex(id: String): Int = parameterIndex[id] ?: -1

    /** Index of part [id], or -1 when the model has no such part. */
    fun partIndex(id: String): Int = partIndex[id] ?: -1

    /** Value of parameter [id], or null when the model has no such parameter. */
    fun value(id: String): Float? = parameterIndex[id]?.let { values[it] }

    /** Moves parameter [index] toward [value] by [weight] (1 = set it), clamped to its range. */
    fun setValue(index: Int, value: Float, weight: Float = 1f) {
        if (index < 0) return
        val current = values[index]
        values[index] = clamp(index, if (weight >= 1f) value else current + (value - current) * weight)
    }

    /** Adds [delta] × [weight] to parameter [index], clamped to its range. */
    fun addValue(index: Int, delta: Float, weight: Float = 1f) {
        if (index < 0) return
        values[index] = clamp(index, values[index] + delta * weight)
    }

    /** Multiplies parameter [index] by [factor], blended in by [weight], clamped to its range. */
    fun multiplyValue(index: Int, factor: Float, weight: Float = 1f) {
        if (index < 0) return
        values[index] = clamp(index, values[index] * (1f + (factor - 1f) * weight))
    }

    /** Sets parameter [id] to [value] (clamped); false when the model has no such parameter. */
    fun set(id: String, value: Float): Boolean {
        val index = parameterIndex(id)
        if (index < 0) return false
        setValue(index, value)
        return true
    }

    /** Sets part [index]'s opacity, clamped to 0-1. */
    fun setPartOpacity(index: Int, opacity: Float) {
        if (index < 0) return
        partOpacities[index] = opacity.coerceIn(0f, 1f)
    }

    /** Remembers the current parameter values (see the class description). */
    fun saveParameters() {
        values.copyInto(saved)
    }

    /** Restores the values remembered by [saveParameters]. */
    fun loadParameters() {
        saved.copyInto(values)
    }

    /** Sets every parameter back to its default, saved values included, and every part to opaque. */
    fun reset() {
        defaults.copyInto(values)
        defaults.copyInto(saved)
        partOpacities.fill(1f)
        opacity = 1f
    }

    private fun clamp(index: Int, value: Float): Float {
        val lo = minimums[index]
        val hi = maximums[index]
        return if (lo <= hi) value.coerceIn(lo, hi) else value
    }
}
