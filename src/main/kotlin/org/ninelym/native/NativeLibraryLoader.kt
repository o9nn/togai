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
    
    /** Loaded at startup: the C++ runtime, ggml and the cognitive engine's neural-symbolic kernel. */
    private val coreLibraries = listOf(
        "c++_shared",
        // ggml from the pinned llama.cpp release (app/src/main/cpp/CMakeLists.txt). Its CPU backend
        // is a set of libggml-cpu-android_*.so variants that ggml itself loads for the device's CPU.
        "ggml-base",
        "ggml",
        // Built from app/src/main/cpp (neural-symbolic kernel used by the cognitive engine)
        "ggml-neural-symbolic"
    )

    /** On-device language models: llama.cpp and its JNI bridge (org.ninelym.jni.LlamaCppJni). */
    private val aiLibraries = listOf("llama", "llama-jni")

    /** Key-value storage (MMKV, from its Maven package). */
    private val storageLibraries = listOf("mmkv")

    /**
     * Live2D models: `libcubism-jni.so`, built from app/src/main/cpp with Purism Core (the
     * MIT-licensed Cubism Core reimplementation) and shipped in the APK. Used through
     * [requireLibrary] by org.ninelym.animation.CubismJni.
     */
    private val animationLibraries = listOf("cubism-jni")

    /** Load the libraries every launch needs ([coreLibraries]). */
    fun loadCoreLibraries() {
        Log.i(TAG, "Loading core libraries...")
        loadLibraries(coreLibraries)
    }

    /** Load llama.cpp for on-device language models. [enableGPU] is ignored: the build is CPU-only. */
    fun loadAILibraries(@Suppress("UNUSED_PARAMETER") enableGPU: Boolean = true) {
        Log.i(TAG, "Loading AI libraries...")
        loadLibraries(aiLibraries)
    }

    /** Load the storage libraries. */
    fun loadStorageLibraries() {
        Log.i(TAG, "Loading storage libraries...")
        loadLibraries(storageLibraries)
    }

    /** Load the Live2D library (libcubism-jni.so). */
    fun loadAnimationLibraries() {
        Log.i(TAG, "Loading animation libraries...")
        loadLibraries(animationLibraries)
    }

    /** Load every library the app can use; missing ones are recorded in [getFailedLibraries]. */
    fun loadAllLibraries(@Suppress("UNUSED_PARAMETER") enableGPU: Boolean = true) {
        Log.i(TAG, "Loading all native libraries...")
        loadCoreLibraries()
        loadStorageLibraries()
        loadAILibraries()
        loadAnimationLibraries()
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
            aiLoaded = aiLibraries.count { loadedLibraries.contains(it) }
        )
    }
}

/**
 * Statistics about loaded native libraries
 */
data class LibraryStatistics(
    val totalLoaded: Int,
    val coreLoaded: Int,
    val aiLoaded: Int
)
