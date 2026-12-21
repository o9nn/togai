package org.ninelym.animation

import org.ninelym.layla.character.Expression
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import java.io.Closeable
import java.io.File

/**
 * A Live2D model ready to animate and draw: the native model ([core], Purism Core through
 * `libcubism-jni.so`) driven by a [CubismAnimator].
 *
 * The app's avatar state drives it: [showExpression] maps the character's [Expression] to the
 * model's expressions and motion groups by name ([MOOD_KEYWORDS]), [setLipSync] takes the speech
 * level, and [update] advances the animation and deforms the model. [CubismRenderer] draws [core].
 * All methods are thread-safe (the renderer calls [update] on the GL thread).
 */
class Live2DAvatar private constructor(
    /** Directory of the model files. */
    val modelDir: File,
    /** The model settings. */
    val settings: Model3Settings,
    /** The native model. */
    val core: CubismCoreModel,
    /** The animation. */
    val animator: CubismAnimator
) : Closeable {

    /**
     * What this runtime draws or animates differently from the Cubism Editor for this model (e.g.
     * physics not simulated, blend modes drawn as normal); empty when nothing.
     */
    val limitations: List<String> = buildList {
        if (animator.hasUnsimulatedPhysics) add("physics (${settings.physics}) is not simulated, so hair and clothes do not sway")
        val advanced = core.blendModes.map { it and 0xff }.filter { it !in SUPPORTED_BLEND_MODES }.distinct()
        if (advanced.isNotEmpty()) add("${advanced.size} advanced blend mode(s) are drawn as normal blending")
        if (core.offscreenCount > 0) add("${core.offscreenCount} offscreen group(s) are drawn without offscreen compositing")
    }

    /** Expressions of the model, by name. */
    val expressionNames: List<String> get() = animator.expressions.keys.toList()

    /** Motion groups of the model. */
    val motionGroups: List<String> get() = animator.motions.keys.toList()

    /** True once [close] was called. */
    @Volatile
    var isClosed: Boolean = false
        private set

    /** Advances the animation by [deltaSeconds] and deforms the model; false (doing nothing) once closed. */
    @Synchronized
    fun update(deltaSeconds: Float): Boolean {
        if (isClosed) return false
        animator.update(deltaSeconds)
        core.update()
        return true
    }

    /**
     * Shows [expression]: the model's expression and motion group named after it (see
     * [MOOD_KEYWORDS]); [Expression.NEUTRAL] without a matching expression clears the expression.
     * Returns the expression and motion group used (null when the model has none for it).
     */
    @Synchronized
    fun showExpression(expression: Expression): Pair<String?, String?> =
        animator.showMood(MOOD_KEYWORDS.getValue(expression))

    /** Shows the model's expression [name]; false when it has none of that name. */
    @Synchronized
    fun setExpression(name: String): Boolean = animator.setExpression(name)

    /** Sets the speech level that opens the mouth, 0-1. */
    @Synchronized
    fun setLipSync(level: Float) {
        animator.lipSync.level = level
    }

    /** Starts motion [index] of [group]; false when it doesn't exist or a more important motion plays. */
    @Synchronized
    fun startMotion(group: String, index: Int, priority: MotionPriority = MotionPriority.NORMAL): Boolean =
        animator.startMotion(group, index, priority)

    /**
     * Plays [motion]: a motion group name (a random motion of it) or a `.motion3.json` file name.
     * False when the model has neither or a more important motion plays.
     */
    @Synchronized
    fun playMotion(motion: String, priority: MotionPriority = MotionPriority.NORMAL): Boolean {
        val group = animator.motions.keys.firstOrNull { it.equals(motion, ignoreCase = true) }
        return if (group != null) animator.startRandomMotion(group, priority) else animator.startMotionFile(motion, priority)
    }

    /** True when model-space point ([x], [y]) is inside hit area [name] (by its drawable's vertex bounds). */
    @Synchronized
    fun hitTest(name: String, x: Float, y: Float): Boolean {
        val area = settings.hitAreas.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return false
        return core.hitTest(core.drawableIndex(area.drawableId), x, y)
    }

    /** Name of the first hit area containing model-space point ([x], [y]), or null. */
    @Synchronized
    fun hitAreaAt(x: Float, y: Float): String? = if (isClosed) null else
        settings.hitAreas.firstOrNull { core.hitTest(core.drawableIndex(it.drawableId), x, y) }?.name

    /**
     * Lets the language model choose the expression (and, if [motionGroup] is given, the motion of
     * that group) that fits what the character is saying, then shows it. Returns the expression.
     */
    suspend fun reactTo(
        spokenText: String,
        motionGroup: String? = null,
        modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() }
    ): Result<String> {
        val names = expressionNames
        if (names.isEmpty()) return Result.failure(IllegalStateException("The Live2D model has no expressions"))
        val model = modelProvider().getOrElse { return Result.failure(it) }
        val chosen = model.ask(
            "You animate a Live2D character. Pick the facial expression that fits the line. " +
                "Reply with exactly one of: ${names.joinToString(", ")}.",
            "Line: \"$spokenText\"",
            GenerationOptions(temperature = 0f, maxTokens = 10)
        ).mapCatching { reply ->
            names.firstOrNull { reply.contains(it, ignoreCase = true) }
                ?: throw IllegalStateException("Model did not name an expression: $reply")
        }.getOrElse { return Result.failure(it) }
        setExpression(chosen)
        val motions = motionGroup?.let { animator.motions[it] }
        if (!motions.isNullOrEmpty()) {
            val motionNames = motions.map { File(it.reference.file).name.removeSuffix(".motion3.json") }
            model.ask(
                "Pick the body motion that fits the line. Reply with exactly one of: ${motionNames.joinToString(", ")}.",
                "Line: \"$spokenText\"",
                GenerationOptions(temperature = 0f, maxTokens = 10)
            ).getOrNull()?.let { reply ->
                motionNames.indexOfFirst { reply.contains(it, ignoreCase = true) }.takeIf { it >= 0 }?.let { startMotion(motionGroup, it) }
            }
        }
        return Result.success(chosen)
    }

    /** Frees the native model (a renderer still holding the avatar then draws nothing). */
    @Synchronized
    override fun close() {
        isClosed = true
        core.close()
    }

    companion object {
        /** Color blend modes the renderer draws exactly: normal, additive and multiplicative. */
        val SUPPORTED_BLEND_MODES = setOf(
            CubismCoreModel.BLEND_NORMAL, CubismCoreModel.BLEND_ADD_COMPATIBLE, CubismCoreModel.BLEND_MULTIPLY_COMPATIBLE,
            CubismCoreModel.BLEND_ADD, CubismCoreModel.BLEND_MULTIPLY
        )

        /** Names (matched equal, then contained, ignoring case) of the model expressions and motion groups for each [Expression]. */
        val MOOD_KEYWORDS: Map<Expression, List<String>> = mapOf(
            Expression.NEUTRAL to listOf("neutral", "normal", "default"),
            Expression.HAPPY to listOf("happy", "smile", "joy", "glad"),
            Expression.SAD to listOf("sad", "cry", "sorrow"),
            Expression.SURPRISED to listOf("surprised", "surprise", "shock"),
            Expression.ANGRY to listOf("angry", "anger", "mad", "rage"),
            Expression.THINKING to listOf("thinking", "think", "ponder"),
            Expression.CONFUSED to listOf("confused", "confuse", "puzzled", "doubt")
        )

        /**
         * Loads the model described by the `.model3.json` [settingsFile]: its `.moc3` file in the
         * Live2D core, motions, expressions and pose.
         * @throws Live2DFormatException or IllegalArgumentException naming the file at fault
         * @throws IllegalStateException when the Live2D runtime library cannot be loaded
         */
        fun load(settingsFile: File): Live2DAvatar {
            val settings = Model3Settings.load(settingsFile)
            val dir = settingsFile.parentFile ?: File(".")
            val mocFile = settings.resolve(dir, settings.moc)
            if (!mocFile.isFile) throw Live2DFormatException("The model's .moc3 file ${settings.moc} is missing")
            val core = try {
                CubismCoreModel.load(mocFile.readBytes())
            } catch (e: IllegalArgumentException) {
                throw Live2DFormatException("${settings.moc}: ${e.message}", e)
            }
            try {
                return Live2DAvatar(dir, settings, core, CubismAnimator.load(settings, dir, core.state))
            } catch (e: Exception) {
                core.close()
                throw e
            }
        }
    }
}
