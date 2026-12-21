package org.ninelym.togai

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.ninelym.native.NativeLibraryLoader
import org.ninelym.optimization.MemoryOptimizer
import org.ninelym.optimization.PerformanceMonitor
import org.ninelym.quantum.QuantumNeuralProcessor
import org.ninelym.evolution.MultimodalOrchestrator
import org.ninelym.togai.ai.ModelSettings

/**
 * Main Application class for Togai (9mly)
 * 
 * Initializes core systems and owns the app's service container, [layla]:
 * - Native library loading (only libraries packaged in the APK load; none is fatal)
 * - Memory optimization
 * - Performance monitoring
 * - Quantum circuit simulation (small state-vector simulator)
 * - Multimodal AI orchestration
 */
class TogaiApplication : Application() {
    
    private val TAG = "TogaiApplication"
    
    // Application scope for background operations
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    
    // Core systems
    lateinit var memoryOptimizer: MemoryOptimizer
        private set
    
    lateinit var performanceMonitor: PerformanceMonitor
        private set
    
    lateinit var quantumProcessor: QuantumNeuralProcessor
        private set
    
    lateinit var multimodalOrchestrator: MultimodalOrchestrator
        private set

    /**
     * The app's feature services (chat, memories, documents, calendar, voice, ...), created on
     * first use with this application's context and private storage.
     */
    val layla: org.ninelym.layla.LaylaAssistant by lazy { org.ninelym.layla.LaylaAssistant(this) }

    /** Completed once [layla] has been built (in the background at startup). */
    private val laylaReady = kotlinx.coroutines.CompletableDeferred<org.ninelym.layla.LaylaAssistant>()
    
    override fun onCreate() {
        super.onCreate()
        
        Log.i(TAG, "Togai Application starting...")
        Log.i(TAG, "Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        
        // Key-value store used by ResponseCache; must be initialised before any MMKV instance
        try {
            com.tencent.mmkv.MMKV.initialize(this)
        } catch (e: Throwable) {
            // MMKV's native library is missing (e.g. on a host JVM); ResponseCache then can't be used
            Log.w(TAG, "MMKV unavailable: ${e.message}")
        }

        // All character/AI text comes from this model endpoint
        ModelSettings.apply(this)

        // Build the feature services off the main thread (they open databases, key stores and
        // clients); everything below that needs them waits for this instead of blocking startup
        applicationScope.launch { laylaReady.complete(layla) }

        // Initialize core systems
        initializeCoreSystem()
        
        // Load native libraries
        loadNativeLibraries()
        
        // Initialize AI systems
        initializeAISystems()

        // Open the chat database and load saved conversations off the main thread
        applicationScope.launch {
            try {
                layla.chatService.awaitLoaded()
                layla.chatService.loadError?.let { Log.e(TAG, "Saved conversations could not be loaded", it) }
            } catch (e: Exception) {
                Log.e(TAG, "Chat service unavailable", e)
            }
        }

        startAccountAndDataServices()
        startCognitiveEngine()
        
        Log.i(TAG, "Togai Application initialized successfully")
    }
    
    /**
     * Sign-in, billing, analytics, privacy and sync: restores the saved session, measures
     * foreground sessions and chat outcomes into local analytics, restores purchases from Google
     * Play, and starts the offline sync queue (delivered through cloud sync once it is set up).
     */
    private fun startAccountAndDataServices() {
        try {
            registerActivityLifecycleCallbacks(
                org.ninelym.layla.analytics.SessionTracker(applicationScope) { laylaReady.await().analyticsService }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Session tracking unavailable", e)
        }
        applicationScope.launch {
            runCatching { layla.analyticsService.initialize(privacyRespecting = true) }
                .onFailure { Log.e(TAG, "Analytics unavailable", it) }
            runCatching { org.ninelym.layla.analytics.ChatAnalyticsObserver(layla.chatService, layla.analyticsService).start(applicationScope) }
                .onFailure { Log.e(TAG, "Chat analytics unavailable", it) }
            layla.authService.initialize().onFailure { Log.e(TAG, "Saved session could not be restored", it) }
            runCatching { layla.offlineSync?.initialize(layla.cloudSyncService) }
                .onFailure { Log.e(TAG, "Offline sync queue unavailable", it) }
            val user = layla.authService.currentUser.value
            if (layla.cloudSyncService.isEnabled && user != null) {
                layla.cloudSyncService.initialize(user.id).onFailure { Log.w(TAG, "Cloud sync not connected: ${it.message}") }
            }
            runCatching { layla.privacyService.initialize() }.onFailure { Log.e(TAG, "Privacy service unavailable", it) }
        }
        applicationScope.launch {
            layla.billingService.initialize().onFailure { Log.w(TAG, "Google Play Billing unavailable: ${it.message}") }
        }
    }

    /**
     * Restores the cognitive engine's saved state, then feeds it the chat history and saved
     * memories (live), runs its attention cycle and saves it periodically ([org.ninelym.layla.cognition.CognitionService]).
     */
    private fun startCognitiveEngine() {
        applicationScope.launch {
            val cognition = layla.cognition
            cognition.restore().onFailure { Log.e(TAG, "Cognitive engine state not restored", it) }
            val chats = runCatching { layla.chatService.awaitLoaded() }.isSuccess && layla.chatService.loadError == null
            val memories = runCatching { layla.memoryStore.observeAll() }
                .onFailure { Log.e(TAG, "Memories unavailable to the cognitive engine", it) }.getOrNull()
            // Only feed the chat history once it is loaded, so an empty list never means "deleted"
            cognition.start(applicationScope, if (chats) layla.chatService.conversations else null, memories)
        }
    }

    /**
     * Initialize core optimization systems
     */
    private fun initializeCoreSystem() {
        try {
            // Initialize memory optimizer
            memoryOptimizer = MemoryOptimizer(this)
            Log.i(TAG, "✓ Memory optimizer initialized")
            
            // Initialize performance monitor
            performanceMonitor = PerformanceMonitor()
            Log.i(TAG, "✓ Performance monitor initialized")
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize core systems", e)
            throw e
        }
    }
    
    /**
     * Load native libraries
     */
    private fun loadNativeLibraries() {
        try {
            performanceMonitor.measureSync("load_native_libraries") {
                // Only libraries the app ships are loaded at startup; features load the rest on
                // demand with NativeLibraryLoader.requireLibrary and report a clear error if absent.
                NativeLibraryLoader.loadCoreLibraries()
                val stats = NativeLibraryLoader.getStatistics()
                Log.i(TAG, "Loaded ${stats.totalLoaded} native libraries; unavailable: " +
                    NativeLibraryLoader.getFailedLibraries().keys.joinToString())
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to load native libraries", e)
            // Continue with reduced functionality
        }
    }
    
    /**
     * Initialize AI systems
     */
    private fun initializeAISystems() {
        applicationScope.launch {
            try {
                // Initialize quantum processor
                quantumProcessor = QuantumNeuralProcessor()
                quantumProcessor.initialize()
                Log.i(TAG, "✓ Quantum processor initialized")
                
                // Initialize multimodal orchestrator
                multimodalOrchestrator = MultimodalOrchestrator(
                    memoryOptimizer = memoryOptimizer,
                    performanceMonitor = performanceMonitor,
                    quantumProcessor = quantumProcessor
                )
                
                multimodalOrchestrator.initialize()
                Log.i(TAG, "✓ Multimodal orchestrator initialized")
                
                // Log capabilities
                val capabilities = multimodalOrchestrator.getCapabilities()
                Log.i(TAG, "AI Capabilities:")
                Log.i(TAG, "  - Language Processing: ${capabilities.languageProcessing}")
                Log.i(TAG, "  - Image Generation: ${capabilities.imageGeneration}")
                Log.i(TAG, "  - Speech Processing: ${capabilities.speechProcessing}")
                Log.i(TAG, "  - Quantum Processing: ${capabilities.quantumProcessing}")
                Log.i(TAG, "  - Multimodal Fusion: ${capabilities.multimodalFusion}")
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize AI systems", e)
            }
        }
    }
    
    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "Low memory warning received")
        
        // Trigger aggressive cleanup
        memoryOptimizer.clearAllCaches()
        System.gc()
    }
    
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.w(TAG, "Trim memory: level=$level")

        // The UI went to the background or memory is short: persist the cognitive engine now
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            applicationScope.launch { layla.cognition.saveIfChanged().onFailure { Log.e(TAG, "Cognitive engine not saved", it) } }
        }
        
        when (level) {
            TRIM_MEMORY_RUNNING_CRITICAL,
            TRIM_MEMORY_COMPLETE -> {
                // Critical memory pressure
                memoryOptimizer.clearAllCaches()
                System.gc()
            }
            TRIM_MEMORY_RUNNING_LOW,
            TRIM_MEMORY_MODERATE -> {
                // Moderate memory pressure
                memoryOptimizer.clearAllCaches()
            }
        }
    }
    
    override fun onTerminate() {
        super.onTerminate()
        Log.i(TAG, "Togai Application terminating...")
        
        // Shutdown systems
        try {
            memoryOptimizer.shutdown()
            performanceMonitor.shutdown()
            quantumProcessor.shutdown()
            multimodalOrchestrator.shutdown()
        } catch (e: Exception) {
            Log.e(TAG, "Error during shutdown", e)
        }
    }
    
    companion object {
        /**
         * Get application instance
         */
        fun getInstance(application: Application): TogaiApplication {
            return application as TogaiApplication
        }
    }
}
