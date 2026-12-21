package org.ninelym.layla.sd

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.ninelym.ai.ImageGenerationResult
import org.ninelym.ai.ImageStyle
import org.ninelym.ai.LocalImageGenerator
import org.ninelym.ai.SamplerSettings
import org.ninelym.llm.LanguageModels
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stable Diffusion Service: text-to-image generation with the served diffusion model (an
 * OpenAI-compatible `/images/generations` endpoint, see [LocalImageGenerator]).
 *
 * The negative prompt, steps, guidance scale and seed of each request are sent to the server.
 * Generated PNGs are written to [outputDir]; the history (image paths and the settings each image
 * was rendered with) is stored in [historyDao] when there is one, and loaded by [initialize].
 * [cancelTask] cancels a running generation, which aborts its HTTP request.
 */
class StableDiffusionService(
    private val outputDir: File = File(System.getProperty("java.io.tmpdir"), "togai-sd"),
    /** Persistent history; null keeps the history in memory only (e.g. in tests). */
    private val historyDao: ImageHistoryDao? = null
) {

    private var imageGenerator = LocalImageGenerator()

    private val _history = MutableStateFlow<List<GenerationRecord>>(emptyList())

    /** Generated images, oldest first. */
    val history: StateFlow<List<GenerationRecord>> = _history.asStateFlow()

    private class Running(val task: GenerationTask, val job: Deferred<*>)

    private val running = ConcurrentHashMap<String, Running>()

    private val _activeTasks = MutableStateFlow<List<GenerationTask>>(emptyList())

    /** Generations in progress. */
    val activeTasks: StateFlow<List<GenerationTask>> = _activeTasks.asStateFlow()

    @Volatile
    private var isInitialized = false
    private var historyLoaded = false
    private var currentModel: ModelInfo? = null

    /**
     * Prepares the generator and loads the stored history (once).
     */
    suspend fun initialize(): Result<Unit> {
        return try {
            if (!imageGenerator.initialize()) return Result.failure(Exception("Failed to initialize image generator"))
            if (!historyLoaded) {
                historyDao?.let { dao -> _history.value = withContext(Dispatchers.IO) { dao.all() }.map { it.toRecord() } }
                historyLoaded = true
            }
            isInitialized = true
            loadDefaultModel()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Generates an image from [prompt]. [negativePrompt], [steps], [guidanceScale] and [seed] are
     * sent to the server with the request. Fails with [GenerationCancelledException] if the task is
     * cancelled with [cancelTask].
     */
    suspend fun generateImage(
        prompt: String,
        style: ImageStyle = ImageStyle.DEFAULT,
        negativePrompt: String? = null,
        steps: Int = 20,
        guidanceScale: Float = 7.5f,
        seed: Long? = null
    ): Result<GeneratedImage> {
        if (!isInitialized) {
            return Result.failure(Exception("Service not initialized"))
        }
        val parameters = GenerationParameters(
            prompt = prompt,
            negativePrompt = negativePrompt?.takeIf { it.isNotBlank() },
            steps = steps,
            guidanceScale = guidanceScale,
            seed = seed
        )
        val taskId = generateTaskId()
        val task = GenerationTask(
            id = taskId,
            prompt = prompt,
            style = style,
            startTime = System.currentTimeMillis(),
            status = GenerationStatus.PROCESSING
        )
        return supervisorScope {
            val job = async(Dispatchers.IO) { render(taskId, style, parameters) }
            running[taskId] = Running(task, job)
            publishTasks()
            try {
                val image = job.await()
                val record = GenerationRecord(image, parameters)
                _history.update { it + record }
                historyDao?.upsert(record.toEntity())
                Result.success(image)
            } catch (e: CancellationException) {
                // Cancelled through cancelTask (the caller itself is still active): report it
                if (job.isCancelled && coroutineContext[kotlinx.coroutines.Job]?.isActive == true) {
                    Result.failure(GenerationCancelledException(taskId))
                } else throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                running.remove(taskId)
                publishTasks()
            }
        }
    }

    private suspend fun render(taskId: String, style: ImageStyle, parameters: GenerationParameters): GeneratedImage {
        val sampler = SamplerSettings(parameters.negativePrompt, parameters.steps, parameters.guidanceScale, parameters.seed)
        return when (val result = imageGenerator.generateImage(parameters.prompt, style, null, sampler)) {
            is ImageGenerationResult.Success -> {
                outputDir.mkdirs()
                val imageFile = File(outputDir, "$taskId.png")
                imageFile.writeBytes(result.image.imageData)
                GeneratedImage(
                    id = taskId,
                    prompt = parameters.prompt,
                    imagePath = imageFile.absolutePath,
                    timestamp = System.currentTimeMillis(),
                    style = style,
                    model = result.image.modelUsed
                )
            }
            is ImageGenerationResult.Error -> throw Exception(result.message)
        }
    }

    private fun publishTasks() {
        _activeTasks.value = running.values.map { it.task }.sortedBy { it.startTime }
    }

    /**
     * Generation history, oldest first
     */
    fun getHistory(): List<GenerationRecord> = _history.value

    /**
     * Clears the history and deletes the generated image files.
     */
    suspend fun clearHistory(): Result<Unit> {
        return try {
            _history.value.forEach { File(it.image.imagePath).delete() }
            _history.value = emptyList()
            historyDao?.clear()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Deletes one generated image and its history entry. */
    suspend fun deleteImage(imageId: String): Result<Unit> = runCatching {
        _history.value.firstOrNull { it.image.id == imageId }?.let { File(it.image.imagePath).delete() }
        _history.update { list -> list.filterNot { it.image.id == imageId } }
        historyDao?.delete(imageId)
    }

    /**
     * Generations in progress
     */
    fun getActiveTasks(): List<GenerationTask> = _activeTasks.value

    /**
     * Cancels a running generation: its coroutine is cancelled, which aborts the HTTP request to
     * the image server, and [generateImage] returns a [GenerationCancelledException]. Cancelling a
     * task that is not running (already finished, or unknown) does nothing.
     */
    fun cancelTask(taskId: String): Result<Unit> {
        running[taskId]?.job?.cancel(CancellationException("Cancelled by the user"))
        return Result.success(Unit)
    }

    /**
     * Selects the served image model [modelName]
     */
    suspend fun loadModel(modelName: String): Result<Unit> {
        return try {
            // Select the image model by its id on the serving endpoint
            val generator = LocalImageGenerator(imageModels = mapOf("base" to modelName))
            if (!generator.initialize()) return Result.failure(Exception("Failed to initialize image generator"))
            imageGenerator = generator
            currentModel = ModelInfo(
                name = modelName,
                path = LanguageModels.currentMediaEndpoint().getOrNull()?.config?.baseUrl ?: "unconfigured",
                loadedAt = System.currentTimeMillis()
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get current model info
     */
    fun getCurrentModel(): ModelInfo? = currentModel

    private fun loadDefaultModel() {
        if (currentModel != null) return
        currentModel = ModelInfo(
            name = LocalImageGenerator.DEFAULT_IMAGE_MODEL,
            path = LanguageModels.currentMediaEndpoint().getOrNull()?.config?.baseUrl ?: "unconfigured",
            loadedAt = System.currentTimeMillis()
        )
    }

    private fun generateTaskId(): String = "gen_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
}

/** A generation was cancelled with [StableDiffusionService.cancelTask]. */
class GenerationCancelledException(taskId: String) : CancellationException("Image generation $taskId was cancelled")

/**
 * Generated image data
 */
data class GeneratedImage(
    /** Generation id. */
    val id: String,
    /** The prompt the user entered. */
    val prompt: String,
    /** Absolute path of the PNG. */
    val imagePath: String,
    /** When it was generated, epoch milliseconds. */
    val timestamp: Long,
    /** Style applied to the prompt. */
    val style: ImageStyle,
    /** Served model id that rendered it. */
    val model: String
)

/**
 * The settings an image was requested with (all sent to the server)
 */
data class GenerationParameters(
    /** The prompt the user entered. */
    val prompt: String,
    /** What the image should not contain. */
    val negativePrompt: String?,
    /** Sampling steps. */
    val steps: Int,
    /** Guidance scale (CFG). */
    val guidanceScale: Float,
    /** Seed, or null for one chosen by the server. */
    val seed: Long?
)

/**
 * Generation record with parameters
 */
data class GenerationRecord(
    /** The generated image. */
    val image: GeneratedImage,
    /** The settings it was rendered with. */
    val parameters: GenerationParameters
)

/**
 * Active generation task
 */
data class GenerationTask(
    /** Task id, for [StableDiffusionService.cancelTask]. */
    val id: String,
    /** The prompt being rendered. */
    val prompt: String,
    /** Style applied. */
    val style: ImageStyle,
    /** Start time, epoch milliseconds. */
    val startTime: Long,
    /** Task state. */
    val status: GenerationStatus
)

/**
 * Generation status
 */
enum class GenerationStatus {
    /** Waiting to start. */
    QUEUED,
    /** Rendering on the server. */
    PROCESSING,
    /** Finished. */
    COMPLETED,
    /** Failed. */
    FAILED
}

/**
 * Model information
 */
data class ModelInfo(
    /** Served model id. */
    val name: String,
    /** Base URL of the server serving it. */
    val path: String,
    /** When it was selected, epoch milliseconds. */
    val loadedAt: Long
)

internal fun GenerationRecord.toEntity() = GenerationRecordEntity(
    id = image.id,
    prompt = image.prompt,
    imagePath = image.imagePath,
    timestamp = image.timestamp,
    style = image.style.name,
    model = image.model,
    negativePrompt = parameters.negativePrompt,
    steps = parameters.steps,
    guidanceScale = parameters.guidanceScale,
    seed = parameters.seed
)

internal fun GenerationRecordEntity.toRecord() = GenerationRecord(
    image = GeneratedImage(
        id = id,
        prompt = prompt,
        imagePath = imagePath,
        timestamp = timestamp,
        style = runCatching { ImageStyle.valueOf(style) }.getOrDefault(ImageStyle.DEFAULT),
        model = model
    ),
    parameters = GenerationParameters(prompt, negativePrompt, steps, guidanceScale, seed)
)
