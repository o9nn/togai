package org.ninelym.animation

import java.io.File
import kotlin.random.Random

/** A motion of a model with the settings entry it came from. */
data class LoadedMotion(
    /** The `.model3.json` entry (file, fade overrides, sound). */
    val reference: MotionReference,
    /** The parsed motion. */
    val motion: Motion3
)

/**
 * Animates a Live2D model's [ModelState] from its settings: motions (idle motions whenever nothing
 * else plays), expressions, automatic eye blinking, breathing, lip sync, physics and the pose. Plain Kotlin;
 * [Live2DAvatar] connects it to the native model and the renderer.
 *
 * Each [update]:
 * 1. restores the saved parameter values and applies the playing motions, then saves the result;
 * 2. applies the expressions, eye blink, breath and lip sync on top (not saved);
 * 3. runs the physics (`.physics3.json`, [PhysicsSimulator]): the parameters set so far move the
 *    pendulum chains, which set the hair/clothes parameters (not saved);
 * 4. applies the pose (part cross-fades).
 */
class CubismAnimator(
    /** The model settings. */
    val settings: Model3Settings,
    /** The state animated. */
    val state: ModelState,
    /** Motions by group, in settings order. */
    val motions: Map<String, List<LoadedMotion>>,
    /** Expressions by name, in settings order. */
    val expressions: Map<String, Exp3>,
    /** The pose, if the model has one. */
    val pose: Pose3? = null,
    /** The physics, if the model has it; null turns it off. */
    var physics: PhysicsSimulator? = null,
    /** Automatic blinking; null turns it off. */
    var eyeBlink: EyeBlink? = EyeBlink(),
    /** Breathing; null turns it off. */
    var breath: Breath? = Breath(),
    private val random: Random = Random.Default
) {
    /** Plays the motions. */
    val motionPlayer = MotionPlayer()

    /** Shows the expressions. */
    val expressionPlayer = ExpressionPlayer()

    /** Mouth movement from the speech level. */
    val lipSync = LipSync()

    /**
     * Parameters closed by blinking: the settings' `EyeBlink` group, or — when the settings declare
     * none — the standard `ParamEyeLOpen`/`ParamEyeROpen` if the model has them.
     */
    val eyeBlinkParameterIds: List<String> = settings.eyeBlinkParameterIds.ifEmpty {
        listOf(CubismParameters.PARAM_EYE_L_OPEN, CubismParameters.PARAM_EYE_R_OPEN).filter { state.parameterIndex(it) >= 0 }
    }

    /**
     * Parameters opened by lip sync: the settings' `LipSync` group, or the standard
     * `ParamMouthOpenY` if the settings declare none and the model has it.
     */
    val lipSyncParameterIds: List<String> = settings.lipSyncParameterIds.ifEmpty {
        listOf(CubismParameters.PARAM_MOUTH_OPEN_Y).filter { state.parameterIndex(it) >= 0 }
    }

    /** The motion group played when nothing else plays (`Idle`, any letter case), if the model has one. */
    val idleGroup: String? = motions.keys.firstOrNull { it.equals("Idle", ignoreCase = true) }

    init {
        physics?.reset()
    }

    /** Seconds since the animator started. */
    var time: Float = 0f
        private set

    /** User-data events of motions, as they fire. */
    var onMotionEvent: ((MotionEvent) -> Unit)? = null

    /** Advances the animation by [deltaSeconds] and writes the frame's values into [state]. */
    fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0f, 0.5f)
        time += dt
        state.loadParameters()
        if (motionPlayer.isFinished && idleGroup != null) startRandomMotion(idleGroup, MotionPriority.IDLE)
        val events = motionPlayer.update(time, state, eyeBlinkParameterIds, lipSyncParameterIds)
        state.saveParameters()
        expressionPlayer.update(time, state)
        eyeBlink?.apply(time, state, eyeBlinkParameterIds)
        breath?.apply(time, state)
        lipSync.apply(state, lipSyncParameterIds)
        physics?.update(dt, state)
        pose?.update(dt, state)
        events.forEach { event -> onMotionEvent?.invoke(event) }
    }

    /** Starts motion [index] of [group] with [priority]; false when it doesn't exist or a more important motion plays. */
    fun startMotion(group: String, index: Int, priority: MotionPriority = MotionPriority.NORMAL): Boolean {
        val loaded = motions[group]?.getOrNull(index) ?: return false
        return motionPlayer.start(
            loaded.motion, priority, time, "$group[$index]",
            loaded.reference.fadeInSeconds, loaded.reference.fadeOutSeconds
        )
    }

    /** Starts a random motion of [group]; false when the group is empty or missing or a more important motion plays. */
    fun startRandomMotion(group: String, priority: MotionPriority = MotionPriority.NORMAL): Boolean {
        val list = motions[group] ?: return false
        if (list.isEmpty()) return false
        return startMotion(group, random.nextInt(list.size), priority)
    }

    /** Starts the motion whose file name is [fileName] (any group); false when there is none. */
    fun startMotionFile(fileName: String, priority: MotionPriority = MotionPriority.NORMAL): Boolean {
        val name = File(fileName).name
        for ((group, list) in motions) {
            val index = list.indexOfFirst { File(it.reference.file).name.equals(name, ignoreCase = true) }
            if (index >= 0) return startMotion(group, index, priority)
        }
        return false
    }

    /** Shows expression [name]; false when the model has no such expression. */
    fun setExpression(name: String): Boolean {
        val expression = expressions[name] ?: return false
        if (expressionPlayer.currentName == name) return true
        expressionPlayer.set(name, expression, time)
        return true
    }

    /** Fades out the current expression. */
    fun clearExpression() = expressionPlayer.clear(time)

    /**
     * Shows a mood: the first expression whose name matches one of [keywords] (equal or
     * containing it, ignoring case) and a random motion from a group matching one of them. Returns
     * the names used (expression and/or motion group); both null when the model has nothing that
     * matches, in which case the current expression is faded out.
     */
    fun showMood(keywords: List<String>): Pair<String?, String?> {
        fun matches(name: String) = keywords.any { k -> name.equals(k, ignoreCase = true) || name.contains(k, ignoreCase = true) }
        val expression = keywords.firstNotNullOfOrNull { k -> expressions.keys.firstOrNull { it.equals(k, ignoreCase = true) } }
            ?: expressions.keys.firstOrNull { matches(it) }
        if (expression != null) setExpression(expression) else clearExpression()
        val group = motions.keys.firstOrNull { it != idleGroup && matches(it) }
        if (group != null) startRandomMotion(group, MotionPriority.NORMAL)
        return expression to group
    }

    companion object {
        /**
         * Loads the motions, expressions, pose and physics that [settings] names from [modelDir] and creates
         * an animator for [state].
         * @throws Live2DFormatException naming the first missing or malformed file
         */
        fun load(settings: Model3Settings, modelDir: File, state: ModelState, random: Random = Random.Default): CubismAnimator {
            fun read(path: String): Pair<String, String> {
                val file = settings.resolve(modelDir, path)
                if (!file.isFile) throw Live2DFormatException("The model refers to $path, which is missing")
                return file.readText() to path
            }
            val motions = LinkedHashMap<String, List<LoadedMotion>>()
            settings.motionGroups.forEach { (group, refs) ->
                motions[group] = refs.map { ref -> read(ref.file).let { (text, name) -> LoadedMotion(ref, Motion3.parse(text, name)) } }
            }
            val expressions = LinkedHashMap<String, Exp3>()
            settings.expressions.forEach { ref -> expressions[ref.name] = read(ref.file).let { (text, name) -> Exp3.parse(text, name) } }
            val pose = settings.pose?.let { path -> read(path).let { (text, name) -> Pose3.parse(text, name) } }
            val physics = settings.physics?.let { path -> read(path).let { (text, name) -> PhysicsSimulator(Physics3.parse(text, name)) } }
            return CubismAnimator(settings, state, motions, expressions, pose, physics, random = random)
        }
    }
}
