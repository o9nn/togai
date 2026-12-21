package org.ninelym.togai.ui.image

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.ninelym.ai.ImageStyle
import org.ninelym.layla.sd.GenerationCancelledException
import org.ninelym.layla.sd.GenerationRecord
import org.ninelym.layla.sd.GenerationTask
import org.ninelym.layla.sd.StableDiffusionService
import org.ninelym.layla.sharing.SharingService
import org.ninelym.togai.TogaiApplication

/** The settings the user enters on the Image screen. */
data class ImageRequest(
    /** What to draw. */
    val prompt: String = "",
    /** What to avoid. */
    val negativePrompt: String = "",
    /** Sampling steps. */
    val steps: Int = 20,
    /** Guidance scale (CFG). */
    val guidanceScale: Float = 7.5f,
    /** Seed as typed; blank for a random one. */
    val seed: String = "",
    /** Style added to the prompt. */
    val style: ImageStyle = ImageStyle.DEFAULT
)

/**
 * State and actions of the Image screen, backed by the app's [StableDiffusionService]: the
 * request form, running generations (cancellable), the stored history and sharing an image.
 */
class ImageViewModel(
    private val images: StableDiffusionService,
    private val sharing: SharingService
) : ViewModel() {

    private val _request = MutableStateFlow(ImageRequest())

    /** The form's current values. */
    val request: StateFlow<ImageRequest> = _request.asStateFlow()

    /** Generated images, newest first. */
    val history: StateFlow<List<GenerationRecord>> = images.history
        .map { it.reversed() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Generations in progress. */
    val running: StateFlow<List<GenerationTask>> = images.activeTasks

    private val _error = MutableStateFlow<String?>(null)

    /** The last failure, or null. */
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** True once the service is initialized and the history is loaded. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    init {
        viewModelScope.launch {
            images.initialize()
                .onSuccess { _ready.value = true }
                .onFailure { _error.value = it.message }
        }
    }

    /** Updates the form. */
    fun update(transform: (ImageRequest) -> ImageRequest) {
        _request.value = transform(_request.value)
    }

    /** Starts generating an image with the form's settings. */
    fun generate() {
        val r = _request.value
        if (r.prompt.isBlank()) return
        val seed = r.seed.trim().takeIf { it.isNotEmpty() }?.let {
            it.toLongOrNull() ?: run { _error.value = "The seed must be a whole number"; return }
        }
        _error.value = null
        viewModelScope.launch {
            images.generateImage(r.prompt.trim(), r.style, r.negativePrompt, r.steps, r.guidanceScale, seed)
                .onFailure { if (it !is GenerationCancelledException) _error.value = it.message ?: it.javaClass.simpleName }
        }
    }

    /** Cancels a running generation (its request to the image server is aborted). */
    fun cancel(taskId: String) {
        images.cancelTask(taskId)
    }

    /** Opens the share sheet with an image. */
    fun share(record: GenerationRecord) {
        viewModelScope.launch {
            sharing.shareImage(record.image.imagePath, record.image.prompt).onFailure { _error.value = it.message }
        }
    }

    /** Deletes an image from the history. */
    fun delete(record: GenerationRecord) {
        viewModelScope.launch { images.deleteImage(record.image.id).onFailure { _error.value = it.message } }
    }

    /** Puts an earlier image's settings back into the form. */
    fun reuse(record: GenerationRecord) {
        val p = record.parameters
        _request.value = ImageRequest(p.prompt, p.negativePrompt.orEmpty(), p.steps, p.guidanceScale, p.seed?.toString().orEmpty(), record.image.style)
    }

    /** Clears the error message. */
    fun dismissError() {
        _error.value = null
    }

    companion object {
        /** Creates the view model from the app's service container. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                ImageViewModel(app.layla.sdService, app.layla.sharingService)
            }
        }
    }
}
