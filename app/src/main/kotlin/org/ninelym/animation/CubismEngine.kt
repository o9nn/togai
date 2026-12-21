package org.ninelym.animation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import java.util.concurrent.ConcurrentHashMap

/**
 * Cubism Engine for Live2D Character Animation: the integration point for the Live2D Cubism SDK.
 *
 * The Cubism runtime is proprietary and is not part of this repository or the APK. To use Live2D
 * avatars:
 * 1. Obtain the Cubism SDK for Native from Live2D (licence required) and build a JNI wrapper
 *    library named `libcubism-jni.so` exporting the functions declared in [CubismJni]
 *    (`Java_org_ninelym_animation_CubismJni_cubism_1init`, ...), linked against the Cubism Core and
 *    Framework and rendering with OpenGL ES into the current context.
 * 2. Package it under `app/src/main/jniLibs/arm64-v8a/`, and put each character's model in the
 *    character assets directory (`<characterId>/model.moc3`, `motions/`, `textures/`).
 * 3. Create a [CubismAnimationSink] (it returns null while the library is missing) and add it next
 *    to the Compose avatar with `CompositeAnimationSink` on `EnhancedCharacterService.animationSink`.
 *
 * Until then the library is never loaded blindly: [CubismJni.loadLibrary] goes through
 * [org.ninelym.native.NativeLibraryLoader.requireLibrary], [CubismEngine.initialize] fails with a
 * clear message, and the app shows its own Compose avatar
 * ([org.ninelym.layla.character.AvatarAnimator]).
 */

/**
 * Model state
 */
enum class CubismModelState {
    UNLOADED,
    LOADING,
    READY,
    ERROR
}

/**
 * Motion priority
 */
enum class MotionPriority(val value: Int) {
    NONE(0),
    IDLE(1),
    NORMAL(2),
    FORCE(3)
}

/**
 * Model assets configuration
 */
data class CubismModelAssets(
    val modelPath: String,           // Path to .model3.json
    val motionGroups: Map<String, List<String>> = emptyMap(),  // Group -> motion files
    val expressions: List<String> = emptyList(),   // Expression files
    val textures: List<String> = emptyList()       // Texture files
)

/**
 * Motion data
 */
data class CubismMotion(
    val name: String,
    val group: String,
    val file: String,
    val duration: Float = 0f,
    val loop: Boolean = false
)

/**
 * Expression data
 */
data class CubismExpression(
    val name: String,
    val file: String
)

/**
 * Parameter for live control
 */
data class CubismParameter(
    val id: String,
    val value: Float,
    val defaultValue: Float = 0f,
    val minValue: Float = -1f,
    val maxValue: Float = 1f
)

/**
 * Eye blink settings
 */
data class EyeBlinkSettings(
    val enabled: Boolean = true,
    val intervalSeconds: Float = 3.5f,
    val closingDuration: Float = 0.1f,
    val closedDuration: Float = 0.05f,
    val openingDuration: Float = 0.15f
)

/**
 * Lip sync settings
 */
data class LipSyncSettings(
    val enabled: Boolean = true,
    val gain: Float = 1.0f,
    val parameterIds: List<String> = listOf("ParamMouthOpenY")
)

/**
 * Cubism JNI interface
 */
object CubismJni {

    private var isLoaded = false

    /** Name of the JNI wrapper library (`libcubism-jni.so`). */
    const val LIBRARY = "cubism-jni"

    /** Why the library could not be loaded, if it couldn't. */
    @Volatile
    var loadError: String? = null
        private set

    /** Loads `libcubism-jni.so` if it is packaged; false (with [loadError]) if it isn't. */
    fun loadLibrary(): Boolean {
        if (isLoaded) return true
        return try {
            org.ninelym.native.NativeLibraryLoader.requireLibrary(LIBRARY)
            isLoaded = true
            true
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun isLibraryLoaded(): Boolean = isLoaded

    // Native methods
    @JvmStatic
    external fun cubism_init(): Boolean

    @JvmStatic
    external fun cubism_load_model(modelPath: String): Long  // Returns model handle

    @JvmStatic
    external fun cubism_release_model(handle: Long)

    @JvmStatic
    external fun cubism_update(handle: Long, deltaTime: Float)

    @JvmStatic
    external fun cubism_render(handle: Long)

    @JvmStatic
    external fun cubism_start_motion(handle: Long, group: String, index: Int, priority: Int): Boolean

    @JvmStatic
    external fun cubism_set_expression(handle: Long, name: String)

    @JvmStatic
    external fun cubism_set_parameter(handle: Long, paramId: String, value: Float)

    @JvmStatic
    external fun cubism_get_parameter(handle: Long, paramId: String): Float

    @JvmStatic
    external fun cubism_set_auto_blink(handle: Long, enabled: Boolean)

    @JvmStatic
    external fun cubism_set_lip_sync(handle: Long, value: Float)

    @JvmStatic
    external fun cubism_hit_test(handle: Long, hitAreaName: String, x: Float, y: Float): Boolean

    @JvmStatic
    external fun cubism_get_canvas_width(handle: Long): Float

    @JvmStatic
    external fun cubism_get_canvas_height(handle: Long): Float
}

/**
 * Cubism Model class
 */
class CubismModel(
    val assets: CubismModelAssets
) {
    private var nativeHandle: Long = 0
    private val _state = MutableStateFlow(CubismModelState.UNLOADED)
    val state: StateFlow<CubismModelState> = _state

    private val motions = mutableMapOf<String, MutableList<CubismMotion>>()
    private val expressions = mutableListOf<CubismExpression>()
    private val parameters = ConcurrentHashMap<String, CubismParameter>()

    private var currentExpression: String? = null
    private var currentMotionGroup: String? = null
    private var currentMotionIndex: Int = -1

    /**
     * Load model from assets
     */
    fun load(): Result<Unit> {
        return try {
            _state.value = CubismModelState.LOADING

            // Load motion groups
            assets.motionGroups.forEach { (group, files) ->
                motions[group] = files.mapIndexed { index, file ->
                    CubismMotion(
                        name = "$group$index",
                        group = group,
                        file = file
                    )
                }.toMutableList()
            }

            // Load expressions
            assets.expressions.forEach { file ->
                val name = File(file).nameWithoutExtension
                expressions.add(CubismExpression(name, file))
            }

            // Rendering requires the native Cubism runtime; without it the model is not ready
            if (!CubismJni.isLibraryLoaded()) {
                _state.value = CubismModelState.ERROR
                return Result.failure(Exception("Cubism native runtime is not packaged in this build"))
            }
            nativeHandle = CubismJni.cubism_load_model(assets.modelPath)
            if (nativeHandle == 0L) {
                _state.value = CubismModelState.ERROR
                return Result.failure(Exception("Failed to load native model"))
            }

            _state.value = CubismModelState.READY
            Result.success(Unit)
        } catch (e: Exception) {
            _state.value = CubismModelState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Update model (call every frame)
     */
    fun update(deltaTime: Float) {
        if (_state.value != CubismModelState.READY) return

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_update(nativeHandle, deltaTime)
        }

        // Update auto behaviors
        updateEyeBlink(deltaTime)
    }

    private var blinkTimer = 0f
    private fun updateEyeBlink(deltaTime: Float) {
        blinkTimer += deltaTime
        if (blinkTimer > 3.5f) {
            // Trigger blink
            setParameter("ParamEyeLOpen", 0f)
            setParameter("ParamEyeROpen", 0f)
            blinkTimer = 0f
        }
    }

    /**
     * Render model
     */
    fun render() {
        if (_state.value != CubismModelState.READY) return

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_render(nativeHandle)
        }
    }

    /**
     * Start motion
     */
    fun startMotion(
        group: String,
        index: Int = 0,
        priority: MotionPriority = MotionPriority.NORMAL
    ): Boolean {
        if (_state.value != CubismModelState.READY) return false

        val groupMotions = motions[group] ?: return false
        if (index < 0 || index >= groupMotions.size) return false

        currentMotionGroup = group
        currentMotionIndex = index

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            return CubismJni.cubism_start_motion(nativeHandle, group, index, priority.value)
        }

        return true
    }

    /**
     * Set expression
     */
    fun setExpression(name: String): Boolean {
        if (_state.value != CubismModelState.READY) return false

        val expression = expressions.find { it.name == name } ?: return false
        currentExpression = name

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_set_expression(nativeHandle, name)
        }

        return true
    }

    /**
     * Let the language model choose the expression (and, if [motionGroup] is given, the motion)
     * that fits what the character is saying, then apply it.
     */
    suspend fun reactTo(
        spokenText: String,
        motionGroup: String? = null,
        modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() }
    ): Result<String> {
        if (expressions.isEmpty()) return Result.failure(IllegalStateException("Model has no expressions"))
        val model = modelProvider().getOrElse { return Result.failure(it) }
        val names = expressions.map { it.name }
        val chosen = model.ask(
            "You animate a Live2D character. Pick the facial expression that fits the line. " +
                "Reply with exactly one of: ${names.joinToString(", ")}.",
            "Line: \"$spokenText\"",
            GenerationOptions(temperature = 0f, maxTokens = 10)
        ).mapCatching { reply ->
            names.firstOrNull { reply.contains(it, ignoreCase = true) }
                ?: throw IllegalStateException("Model did not name an expression: $reply")
        }.getOrElse { return Result.failure(it) }
        if (!setExpression(chosen)) return Result.failure(IllegalStateException("Could not set expression $chosen"))
        val groupMotions = motionGroup?.let { motions[it] }
        if (!groupMotions.isNullOrEmpty()) {
            val motionNames = groupMotions.map { File(it.file).nameWithoutExtension }
            model.ask(
                "Pick the body motion that fits the line. Reply with exactly one of: ${motionNames.joinToString(", ")}.",
                "Line: \"$spokenText\"",
                GenerationOptions(temperature = 0f, maxTokens = 10)
            ).getOrNull()?.let { reply ->
                motionNames.indexOfFirst { reply.contains(it, ignoreCase = true) }
                    .takeIf { it >= 0 }?.let { startMotion(motionGroup, it) }
            }
        }
        return Result.success(chosen)
    }

    /**
     * Set parameter value
     */
    fun setParameter(paramId: String, value: Float) {
        val clamped = value.coerceIn(-30f, 30f)
        parameters[paramId] = CubismParameter(paramId, clamped)

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_set_parameter(nativeHandle, paramId, clamped)
        }
    }

    /**
     * Get parameter value
     */
    fun getParameter(paramId: String): Float {
        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            return CubismJni.cubism_get_parameter(nativeHandle, paramId)
        }
        return parameters[paramId]?.value ?: 0f
    }

    /**
     * Set lip sync value (0.0 - 1.0)
     */
    fun setLipSync(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        setParameter("ParamMouthOpenY", clamped)

        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_set_lip_sync(nativeHandle, clamped)
        }
    }

    /**
     * Set auto eye blink
     */
    fun setAutoBlink(enabled: Boolean) {
        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_set_auto_blink(nativeHandle, enabled)
        }
    }

    /**
     * Hit test
     */
    fun hitTest(hitAreaName: String, x: Float, y: Float): Boolean {
        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            return CubismJni.cubism_hit_test(nativeHandle, hitAreaName, x, y)
        }
        return false
    }

    /**
     * Get canvas dimensions
     */
    fun getCanvasSize(): Pair<Float, Float> {
        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            val width = CubismJni.cubism_get_canvas_width(nativeHandle)
            val height = CubismJni.cubism_get_canvas_height(nativeHandle)
            return width to height
        }
        return 1024f to 1024f // Default
    }

    /**
     * Get available motion groups
     */
    fun getMotionGroups(): Set<String> = motions.keys

    /**
     * Get motions in group
     */
    fun getMotionsInGroup(group: String): List<CubismMotion> = motions[group] ?: emptyList()

    /**
     * Get available expressions
     */
    fun getExpressions(): List<CubismExpression> = expressions.toList()

    /**
     * Release model resources
     */
    fun release() {
        if (CubismJni.isLibraryLoaded() && nativeHandle != 0L) {
            CubismJni.cubism_release_model(nativeHandle)
            nativeHandle = 0
        }
        motions.clear()
        expressions.clear()
        parameters.clear()
        _state.value = CubismModelState.UNLOADED
    }
}

/**
 * Cubism Engine - manages multiple models
 */
class CubismEngine {

    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized

    private val models = ConcurrentHashMap<String, CubismModel>()
    private var activeModelId: String? = null

    /**
     * Initialize engine
     */
    fun initialize(): Result<Unit> {
        return try {
            if (!CubismJni.loadLibrary()) {
                return Result.failure(Exception("The Live2D Cubism runtime is not packaged in this build: ${CubismJni.loadError}"))
            }
            if (!CubismJni.cubism_init()) {
                return Result.failure(Exception("Cubism runtime failed to initialize"))
            }

            _initialized.value = true
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Load model
     */
    fun loadModel(id: String, assets: CubismModelAssets): Result<CubismModel> {
        return try {
            val model = CubismModel(assets)
            val result = model.load()

            if (result.isSuccess) {
                models[id] = model
                if (activeModelId == null) {
                    activeModelId = id
                }
                Result.success(model)
            } else {
                Result.failure(result.exceptionOrNull() ?: Exception("Load failed"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get model by ID
     */
    fun getModel(id: String): CubismModel? = models[id]

    /**
     * Get active model
     */
    fun getActiveModel(): CubismModel? = activeModelId?.let { models[it] }

    /**
     * Set active model
     */
    fun setActiveModel(id: String): Boolean {
        return if (models.containsKey(id)) {
            activeModelId = id
            true
        } else {
            false
        }
    }

    /**
     * Update all models
     */
    fun update(deltaTime: Float) {
        models.values.forEach { it.update(deltaTime) }
    }

    /**
     * Render active model
     */
    fun render() {
        getActiveModel()?.render()
    }

    /**
     * Unload model
     */
    fun unloadModel(id: String) {
        models.remove(id)?.release()
        if (activeModelId == id) {
            activeModelId = models.keys.firstOrNull()
        }
    }

    /**
     * Shutdown engine
     */
    fun shutdown() {
        models.values.forEach { it.release() }
        models.clear()
        activeModelId = null
        _initialized.value = false
    }

    /**
     * Get loaded model IDs
     */
    fun getLoadedModelIds(): Set<String> = models.keys
}

/**
 * Common Cubism parameter IDs
 */
object CubismParameters {
    // Head/Face
    const val PARAM_ANGLE_X = "ParamAngleX"
    const val PARAM_ANGLE_Y = "ParamAngleY"
    const val PARAM_ANGLE_Z = "ParamAngleZ"

    // Body
    const val PARAM_BODY_ANGLE_X = "ParamBodyAngleX"
    const val PARAM_BODY_ANGLE_Y = "ParamBodyAngleY"
    const val PARAM_BODY_ANGLE_Z = "ParamBodyAngleZ"

    // Eyes
    const val PARAM_EYE_L_OPEN = "ParamEyeLOpen"
    const val PARAM_EYE_R_OPEN = "ParamEyeROpen"
    const val PARAM_EYE_BALL_X = "ParamEyeBallX"
    const val PARAM_EYE_BALL_Y = "ParamEyeBallY"

    // Brows
    const val PARAM_BROW_L_Y = "ParamBrowLY"
    const val PARAM_BROW_R_Y = "ParamBrowRY"

    // Mouth
    const val PARAM_MOUTH_OPEN_Y = "ParamMouthOpenY"
    const val PARAM_MOUTH_FORM = "ParamMouthForm"

    // Breath
    const val PARAM_BREATH = "ParamBreath"
}

/**
 * Forwards character animation to Live2D models in a [CubismEngine]: expressions by name (the
 * model's expression files named after [org.ninelym.layla.character.Expression], lower case),
 * motions, and lip sync on `ParamMouthOpenY`. Rendering the models to the screen is the job of the
 * Cubism renderer in the native library.
 */
class CubismAnimationSink private constructor(private val engine: CubismEngine) : org.ninelym.layla.character.CharacterAnimationSink {

    override fun showExpression(characterId: String, expression: org.ninelym.layla.character.Expression) {
        engine.getModel(characterId)?.setExpression(expression.name.lowercase())
    }

    override fun playMotion(characterId: String, motionFile: String) {
        val model = engine.getModel(characterId) ?: return
        model.getMotionGroups().forEach { group ->
            val index = model.getMotionsInGroup(group).indexOfFirst { File(it.file).name == File(motionFile).name }
            if (index >= 0) model.startMotion(group, index)
        }
    }

    override fun playLipSync(characterId: String, keyframes: List<org.ninelym.layla.character.Phoneme>) {
        val model = engine.getModel(characterId) ?: return
        model.setLipSync(if (keyframes.isEmpty()) 0f else org.ninelym.layla.character.AvatarAnimator.mouthOpening(keyframes.first().sound))
    }

    companion object {
        /**
         * A sink over [engine] once it is initialized, or null when the Cubism runtime is not
         * packaged (the usual case: the app then uses its Compose avatar only).
         */
        fun create(engine: CubismEngine = CubismEngine()): CubismAnimationSink? =
            if (engine.initialize().isSuccess) CubismAnimationSink(engine) else null
    }
}
