package org.ninelym.native

import android.util.Log
import java.io.File

/**
 * Loads the app's optional native (arm64-v8a) libraries.
 *
 * The lists below name every library a feature can use, but only the ones actually packaged in
 * the APK load; a missing library never stops the app. Each failure is recorded with its reason
 * ([getFailedLibraries]), and a feature that cannot work without a library asks for it with
 * [requireLibrary], which throws a descriptive error instead.
 */
object NativeLibraryLoader {
    private const val TAG = "NativeLibraryLoader"
    private val loadedLibraries: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val failedLibraries = java.util.concurrent.ConcurrentHashMap<String, String>()
    
    /**
     * Core libraries that must be loaded first
     */
    private val coreLibraries = listOf(
        "c++_shared",
        // ggml from the pinned llama.cpp release (app/src/main/cpp/CMakeLists.txt). Its CPU backend
        // is a set of libggml-cpu-android_*.so variants that ggml itself loads for the device's CPU.
        "ggml-base",
        "ggml",
        // Built from app/src/main/cpp (neural-symbolic kernel used by the cognitive engine)
        "ggml-neural-symbolic"
    )
    
    /**
     * AI/ML core libraries
     */
    private val aiLibraries = listOf(
        // llama.cpp and its JNI bridge (org.ninelym.jni.LlamaCppJni), built from app/src/main/cpp
        "llama",
        "llama-jni",
        // not built by this project:
        "onnxruntime",
        "onnxruntime4j_jni",
        "ncnn",
        "tvm4j_runtime_packed"
    )
    
    /**
     * GPU acceleration libraries
     */
    private val gpuLibraries = listOf(
        // The ggml build is CPU-only (no ggml-opencl / ggml-vulkan backend is built)
        "OpenCL"
    )
    
    /**
     * Image generation libraries
     */
    private val imageLibraries = listOf(
        "sd-jni",
        "imaegenerator_gpu",
        "mediapipe_tasks_vision_image_generator_jni"
    )
    
    /**
     * Speech processing libraries
     */
    private val speechLibraries = listOf(
        "kaldi-decoder-core",
        "kaldi-native-fbank-core",
        "sherpa-onnx-jni",
        "piper_phonemize",
        "sentencepiece",
        "sentencepiece_train",
        "ssentencepiece_core",
        "tokenizers-jni",
        "espeak-ng"
    )
    
    /**
     * React Native libraries
     */
    private val reactNativeLibraries = listOf(
        "hermes",
        "hermes_executor",
        "hermesinstancejni",
        "jsi",
        "jsinspector",
        "reactnativejni",
        "react_nativemodule_core",
        "react_render_core",
        "reanimated",
        "rninstance"
    )
    
    /**
     * Storage and data libraries
     */
    private val storageLibraries = listOf(
        "lvdb-jni",
        "mmkv"
    )
    
    /**
     * Animation libraries
     */
    private val animationLibraries = listOf(
        "rive-android",
        "cubism"
    )
    
    /**
     * Cognitive computing libraries
     */
    private val cognitiveLibraries = listOf(
        "laylaQNN",
        "ucd"
    )
    
    /**
     * Performance optimization libraries
     */
    private val performanceLibraries = listOf(
        "openblas",
        "omp",
        "spdlog"
    )
    
    /**
     * Load all core libraries required for basic functionality
     */
    fun loadCoreLibraries() {
        Log.i(TAG, "Loading core libraries...")
        loadLibraries(coreLibraries)
    }
    
    /**
     * Load AI/ML libraries for language models and inference
     */
    fun loadAILibraries(enableGPU: Boolean = true) {
        Log.i(TAG, "Loading AI/ML libraries...")
        loadLibraries(performanceLibraries)
        loadLibraries(aiLibraries)
        
        if (enableGPU) {
            loadLibraries(gpuLibraries, optional = true)
        }
    }
    
    /**
     * Load image generation libraries
     */
    fun loadImageGenerationLibraries() {
        Log.i(TAG, "Loading image generation libraries...")
        loadLibraries(imageLibraries, optional = true)
    }
    
    /**
     * Load speech processing libraries
     */
    fun loadSpeechLibraries() {
        Log.i(TAG, "Loading speech processing libraries...")
        loadLibraries(speechLibraries, optional = true)
    }
    
    /**
     * Load React Native framework libraries
     */
    fun loadReactNativeLibraries() {
        Log.i(TAG, "Loading React Native libraries...")
        loadLibraries(reactNativeLibraries)
    }
    
    /**
     * Load storage and database libraries
     */
    fun loadStorageLibraries() {
        Log.i(TAG, "Loading storage libraries...")
        loadLibraries(storageLibraries)
    }
    
    /**
     * Load animation libraries for character system
     */
    fun loadAnimationLibraries() {
        Log.i(TAG, "Loading animation libraries...")
        loadLibraries(animationLibraries, optional = true)
    }
    
    /**
     * Load cognitive computing libraries
     */
    fun loadCognitiveLibraries() {
        Log.i(TAG, "Loading cognitive computing libraries...")
        loadLibraries(cognitiveLibraries, optional = true)
    }
    
    /**
     * Load all libraries (full initialization)
     */
    fun loadAllLibraries(enableGPU: Boolean = true) {
        Log.i(TAG, "Loading all native libraries...")
        
        loadCoreLibraries()
        loadStorageLibraries()
        loadAILibraries(enableGPU)
        loadImageGenerationLibraries()
        loadSpeechLibraries()
        loadReactNativeLibraries()
        loadAnimationLibraries()
        loadCognitiveLibraries()
        
        Log.i(TAG, "Loaded ${loadedLibraries.size} native libraries")
    }
    
    /**
     * Load a list of libraries
     */
    private fun loadLibraries(libraries: List<String>, @Suppress("UNUSED_PARAMETER") optional: Boolean = true) {
        for (lib in libraries) {
            loadLibrary(lib)
        }
    }

    /**
     * Load a single library. Never throws: an unavailable library (UnsatisfiedLinkError, which is
     * an Error, or a SecurityException) is recorded in [failedLibraries] and logged.
     */
    private fun loadLibrary(name: String): Boolean {
        if (loadedLibraries.contains(name)) return true
        return try {
            System.loadLibrary(name)
            loadedLibraries.add(name)
            failedLibraries.remove(name)
            Log.d(TAG, "Loaded library: lib$name.so")
            true
        } catch (t: Throwable) {
            failedLibraries[name] = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "Library not available: lib$name.so (${t.javaClass.simpleName})")
            false
        }
    }

    /**
     * Load [name] if it isn't loaded yet and throw [IllegalStateException] naming the library when
     * it is not packaged, for features that cannot run without it.
     */
    fun requireLibrary(name: String) {
        check(loadLibrary(name)) {
            "Native library lib$name.so is not available: ${failedLibraries[name]}"
        }
    }

    /** Libraries that failed to load, with the reason each one failed. */
    fun getFailedLibraries(): Map<String, String> = failedLibraries.toMap()

    /**
     * Check if a library is loaded
     */
    fun isLibraryLoaded(name: String): Boolean {
        return loadedLibraries.contains(name)
    }
    
    /**
     * Get list of loaded libraries
     */
    fun getLoadedLibraries(): Set<String> {
        return loadedLibraries.toSet()
    }
    
    /**
     * Get library loading statistics
     */
    fun getStatistics(): LibraryStatistics {
        return LibraryStatistics(
            totalLoaded = loadedLibraries.size,
            coreLoaded = coreLibraries.count { loadedLibraries.contains(it) },
            aiLoaded = aiLibraries.count { loadedLibraries.contains(it) },
            speechLoaded = speechLibraries.count { loadedLibraries.contains(it) },
            reactNativeLoaded = reactNativeLibraries.count { loadedLibraries.contains(it) }
        )
    }
}

/**
 * Statistics about loaded native libraries
 */
data class LibraryStatistics(
    val totalLoaded: Int,
    val coreLoaded: Int,
    val aiLoaded: Int,
    val speechLoaded: Int,
    val reactNativeLoaded: Int
)
