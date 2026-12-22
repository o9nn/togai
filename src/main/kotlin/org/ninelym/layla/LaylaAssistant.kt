package org.ninelym.layla

import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.layla.inference.InferenceConfig
import org.ninelym.layla.inference.InferenceParameters
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.text.TextProcessingService
import org.ninelym.layla.file.FileAccessService
import org.ninelym.layla.file.Permission
import org.ninelym.layla.auth.AuthenticationService
import org.ninelym.layla.auth.OAuthProvider
import org.ninelym.layla.notification.NotificationService
// Phase 2 imports
import org.ninelym.layla.sd.StableDiffusionService
import org.ninelym.layla.voice.VoiceInputService
import org.ninelym.layla.voice.VoiceOutputService
import org.ninelym.layla.character.EnhancedCharacterService
import org.ninelym.layla.tasker.TaskerPluginService
import org.ninelym.layla.calendar.CalendarService
import org.ninelym.layla.taskmgr.EnhancedTaskManagerService
// Phase 3 imports
import org.ninelym.layla.document.DocumentProcessingService
import org.ninelym.layla.billing.BillingService
import org.ninelym.layla.sharing.SharingService
import org.ninelym.layla.tasker.AdvancedTaskerWorkflowService
import org.ninelym.layla.cloud.CloudSyncService
// Phase 4 imports
import org.ninelym.layla.performance.PerformanceOptimizationService
import org.ninelym.layla.privacy.PrivacyEnhancementService
import org.ninelym.layla.analytics.AnalyticsMonitoringService
import kotlinx.coroutines.*

/**
 * Layla AI Assistant - Phase 1, 2, 3 & 4 Integration
 * 
 * Integrates all phases:
 * 
 * Phase 1 Foundation:
 * - AI Inference (LLaMA.cpp)
 * - Chat Interface
 * - Text Processing
 * - File Access
 * - Authentication
 * - Notifications
 * 
 * Phase 2 Enhancement:
 * - Stable Diffusion (Image Generation)
 * - Voice Input/Output
 * - Enhanced Character System
 * - Tasker Plugin
 * - Calendar Integration
 * - Background Task Management
 * 
 * Phase 3 Integration:
 * - Document Processing (PDF, annotation, summarization)
 * - Billing System (Google Play Billing)
 * - Advanced Sharing (Rich content, cloud storage)
 * - Advanced Tasker Workflows (AI decision trees)
 * - Cloud Sync (Optional, privacy-preserving)
 * 
 * Phase 4 Polish & Scale:
 * - Performance Optimization (memory, battery, network)
 * - Privacy Enhancements (dashboard, audit, differential privacy)
 * - Analytics & Monitoring (privacy-respecting metrics)
 * 
 * Based on the Layla Development Roadmap from AndroidManifest.xml analysis.
 */
class LaylaAssistant(
    /** Android context: services that post notifications, share or access files need it. */
    val context: android.content.Context? = null,
    /** Private directory for persistent service data (the app's filesDir on Android). */
    dataDir: java.io.File = context?.filesDir ?: java.io.File(System.getProperty("java.io.tmpdir"), "layla"),
    /** Directory for regenerable output such as exports and generated images (cacheDir on Android). */
    cacheDir: java.io.File = context?.cacheDir ?: java.io.File(System.getProperty("java.io.tmpdir"), "layla-cache")
) {

    // Phase 1 Core services
    val inferenceService = LaylaInferenceService()

    /** The chat feature's database (conversations and messages); null without an Android context. */
    val chatDatabase: org.ninelym.layla.chat.ChatDatabase? = context?.let { org.ninelym.layla.chat.ChatDatabase.create(it) }

    /** Chat conversations, persisted in [chatDatabase] when there is one and loaded at startup. */
    val chatService: ChatService = ChatService(
        inferenceService,
        dao = chatDatabase?.chatDao(),
        // The characters (with their current mood, and Toga's ethical check) from the character service
        characterCatalog = { characterService.chatCharacters() },
        // Saved memories relevant to the user's message (needs the Android context for its store),
        // and what's on screen in other apps when the user enabled "Use screen context in chat"
        promptContext = { userMessage ->
            if (context == null) null else listOfNotNull(
                memoryStore.memoryContextFor(userMessage).takeIf { it.isNotBlank() },
                org.ninelym.togai.integration.screenContextForPrompt()
            ).joinToString("\n\n").ifBlank { null }
        }
    )

    /**
     * The memories feature's Room database. Opened on first use; it needs an Android [context]
     * (accessing it without one fails with a clear error).
     */
    val memoryDatabase: org.ninelym.layla.memory.MemoryDatabase by lazy {
        org.ninelym.layla.memory.MemoryDatabase.create(
            context ?: throw IllegalStateException("The memory store needs an Android Context for its Room database")
        )
    }

    /**
     * Saved memories with semantic search; [org.ninelym.layla.memory.MemoryStore.memoryContextFor]
     * gives the relevant memories for a chat prompt.
     */
    val memoryStore: org.ninelym.layla.memory.MemoryStore by lazy {
        org.ninelym.layla.memory.MemoryStore(memoryDatabase.memoryDao(), org.ninelym.layla.memory.EndpointMemoryEmbedder())
    }

    /** "Remember this" / "Chat with text" logic behind the system-wide text actions. */
    val textProcessingService = TextProcessingService(memories = { memoryStore })
    val fileAccessService = FileAccessService(context = context)
    /** Android Keystore-backed AES-GCM encryption for the account, sync, privacy and queue stores. */
    val crypto: org.ninelym.togai.security.KeyStoreCrypto = org.ninelym.togai.security.KeyStoreCrypto.default()

    /** Local accounts, Google (Firebase) sign-in and the biometric lock; stored encrypted in dataDir/auth. */
    val authService = AuthenticationService(
        storageDir = java.io.File(dataDir, "auth"),
        crypto = crypto,
        identity = context?.let { org.ninelym.layla.auth.FirebaseIdentity(it) }
    )
    val notificationService = NotificationService(context = context)

    // Phase 2 Enhancement services

    /** The image feature's database (generation history); null without an Android context. */
    val imageDatabase: org.ninelym.layla.sd.ImageDatabase? = context?.let { org.ninelym.layla.sd.ImageDatabase.create(it) }

    /** Image generation with the served diffusion model; images and history are kept. */
    val sdService = StableDiffusionService(
        outputDir = java.io.File(dataDir, "images"),
        historyDao = imageDatabase?.historyDao()
    )

    /** Speech-to-text (served Whisper model, or the device's recognizer). */
    val voiceInputService = VoiceInputService(context)

    /** Text-to-speech (served TTS model, or the device's engine); voice profiles are stored. */
    val voiceOutputService = VoiceOutputService(context, profileFile = java.io.File(dataDir, "voice_profiles.preferences_pb"))

    /** State of the app's drawn avatar (expressions, lip sync), fed by [characterService]. */
    val avatarAnimator = org.ninelym.layla.character.AvatarAnimator()

    /** The character feature's database (traits, emotional states); null without an Android context. */
    val characterDatabase: org.ninelym.layla.character.CharacterDatabase? =
        context?.let { org.ninelym.layla.character.CharacterDatabase.create(it) }

    /**
     * The user's imported Live2D models (folders or .zip files with a .model3.json) and their
     * assignment to characters; each import's .moc3 file is checked by the Live2D core (Purism Core).
     */
    val live2dModels = org.ninelym.animation.Live2DModelLibrary(
        java.io.File(dataDir, "live2d"),
        mocValidator = { org.ninelym.animation.CubismCoreModel.validate(it) }
    )

    /** Characters, their personality engines and avatars. */
    val characterService = EnhancedCharacterService(
        live2dModels = live2dModels,
        animationSink = avatarAnimator,
        stateDao = characterDatabase?.stateDao()
    )
    val taskerService = TaskerPluginService(inferenceService, outputDir = java.io.File(cacheDir, "tasker"), context = context)
    /** Device calendar (CalendarContract); needs the calendar permissions at runtime. */
    val calendarService = CalendarService(context)
    /** In-process priority queue plus WorkManager-backed durable tasks. */
    val taskManagerService = EnhancedTaskManagerService(context)


    // Phase 3 Integration services

    /** The document feature's database (library, annotations); null without an Android context. */
    val documentDatabase: org.ninelym.layla.document.DocumentDatabase? =
        context?.let { org.ninelym.layla.document.DocumentDatabase.create(it) }

    /** Documents: PDF/text/DOCX reading, summaries and Q&A with the model. */
    val documentService = DocumentProcessingService(
        context = context,
        dao = documentDatabase?.documentDao(),
        storageDir = java.io.File(dataDir, "documents")
    )

    /** The sharing feature's database (share history, templates); null without an Android context. */
    val sharingDatabase: org.ninelym.layla.sharing.SharingDatabase? =
        context?.let { org.ninelym.layla.sharing.SharingDatabase.create(it) }
    /** Google Play Billing for the products in res/values/billing.xml. */
    val billingService = BillingService(
        gateway = context?.let { org.ninelym.layla.billing.PlayBillingGateway(it) },
        catalog = context?.let { org.ninelym.layla.billing.BillingCatalog.fromResources(it) }
            ?: org.ninelym.layla.billing.BillingCatalog(emptyList(), emptyList()),
        packageName = context?.packageName ?: "org.ninelym.togai"
    )
    val sharingService = SharingService(
        conversations = { chatService.getConversation(it) },
        context = context,
        exportDir = java.io.File(cacheDir, "exports"),
        dao = sharingDatabase?.sharingDao()
    )
    /** AI workflows, stored in [org.ninelym.layla.tasker.WorkflowDatabase] and scheduled with WorkManager. */
    val advancedWorkflowService = AdvancedTaskerWorkflowService(
        notifier = { message -> notificationService.showSimpleNotification("Layla workflow", message, "task_completion") },
        store = context?.let { org.ninelym.layla.tasker.RoomWorkflowStore(org.ninelym.layla.tasker.WorkflowDatabase.get(it).workflowDao()) },
        scheduler = context?.let { org.ninelym.layla.tasker.WorkflowScheduler(it) }
    )
    /**
     * The app's cognitive engine (module :cognitive), persisted in dataDir/cognition and fed by chat
     * and saved memories once started (see TogaiApplication).
     */
    val cognition = org.ninelym.layla.cognition.CognitionService(java.io.File(dataDir, "cognition/engine.json"))

    /** Background tasks the user can schedule from the Tasks screen; their handlers are registered at creation. */
    val appTasks = org.ninelym.layla.taskmgr.AppTaskKinds(
        notify = { title, body -> notificationService.showSimpleNotification(title, body, "task_completion") },
        saveEngine = { cognition.save() },
        embedMemories = {
            if (context == null) Result.failure(IllegalStateException("Memories need an Android Context"))
            else memoryStore.embedPending()
        }
    ).also { it.register() }

    /** Battery/power/memory measurements and the network settings applied to [httpClient]. */
    val performanceService = PerformanceOptimizationService(context)

    /** Shared HTTP client for the app's own services, configured by [performanceService]. */
    val httpClient: okhttp3.OkHttpClient =
        performanceService.configureHttpClient(okhttp3.OkHttpClient.Builder(), cacheDir).build()

    /** End-to-end encrypted sync (Firestore under the Firebase uid, or a key/value server). */
    val cloudSyncService = CloudSyncService(
        http = httpClient,
        crypto = crypto,
        storageDir = java.io.File(dataDir, "sync"),
        firestoreBackend = context?.let { ctx ->
            {
                org.ninelym.layla.auth.FirebaseConfiguration.problem(ctx)
                    ?.let { Result.failure<org.ninelym.layla.cloud.SyncBackend>(IllegalStateException(it)) }
                    ?: Result.success(org.ninelym.layla.cloud.FirestoreSyncBackend())
            }
        }
    )

    /** Offline queue of records delivered through [cloudSyncService]; null without a context. */
    val offlineSync: org.ninelym.togai.sync.OfflineFirstSync? =
        context?.let { org.ninelym.togai.sync.OfflineFirstSync.getInstance(it) }

    // Phase 4 Polish & Scale services
    /** The analytics feature's database; null without an Android context. */
    val analyticsDatabase: org.ninelym.layla.analytics.AnalyticsDatabase? =
        context?.let { org.ninelym.layla.analytics.AnalyticsDatabase.create(it) }
    private val analyticsSettingsFile = java.io.File(dataDir, "analytics_settings.json")

    /** Local-only usage analytics (Room); Firebase Analytics only after the user opts in. */
    val analyticsService = AnalyticsMonitoringService(
        dao = analyticsDatabase?.analyticsDao(),
        settingsFile = analyticsSettingsFile,
        cloudCollection = context?.let { ctx ->
            { on: Boolean ->
                org.ninelym.layla.auth.FirebaseConfiguration.problem(ctx)?.let { if (on) throw IllegalStateException(it) }
                    ?: run {
                        // The measurement components exist (enabled) only while the user has opted in
                        if (on) org.ninelym.layla.analytics.FirebaseMeasurementComponents.setEnabled(ctx, true)
                        com.google.firebase.analytics.FirebaseAnalytics.getInstance(ctx).setAnalyticsCollectionEnabled(on)
                        if (!on) org.ninelym.layla.analytics.FirebaseMeasurementComponents.setEnabled(ctx, false)
                    }
            }
        },
        cloudLogger = context?.let { ctx ->
            { name: String, props: Map<String, String> ->
                val bundle = android.os.Bundle().apply {
                    props.entries.take(25).forEach { (k, v) -> putString(firebaseName(k), v.take(100)) }
                }
                com.google.firebase.analytics.FirebaseAnalytics.getInstance(ctx).logEvent(firebaseName(name), bundle)
            }
        }
    )

    /** Privacy dashboard over the app's real configuration and data stores. */
    val privacyService = PrivacyEnhancementService(
        configProvider = { privacyConfig() },
        auditFile = java.io.File(dataDir, "privacy/audit.enc"),
        crypto = crypto
    )

    init {
        val chatStore = org.ninelym.layla.privacy.ChatDataStore(chatService, context?.getDatabasePath(org.ninelym.layla.chat.ChatDatabase.NAME))
        val accountStore = org.ninelym.layla.privacy.AccountDataStore(authService)
        val analyticsStore = org.ninelym.layla.privacy.AnalyticsDataStore(
            analyticsService, context?.getDatabasePath(org.ninelym.layla.analytics.AnalyticsDatabase.NAME), analyticsSettingsFile
        )
        val syncStore = org.ninelym.layla.privacy.SyncDataStore(
            cloudSyncService,
            queueFiles = { java.io.File(dataDir, "sync_queue").listFiles()?.toList().orEmpty() },
            clearQueue = { offlineSync?.clear() ?: 0 }
        )
        val known = listOf(chatStore, accountStore, analyticsStore, syncStore)
        known.forEach { privacyService.registerStore(it) }
        val databasesDir = context?.getDatabasePath("x")?.parentFile
        privacyService.registerStore(org.ninelym.layla.privacy.OtherAppFilesStore(
            roots = listOfNotNull(dataDir, databasesDir),
            claimed = {
                known.flatMap { it.files() }.toSet() + listOfNotNull(
                    java.io.File(dataDir, "privacy"), java.io.File(dataDir, "auth"), java.io.File(dataDir, "sync"),
                    java.io.File(dataDir, "sync_queue")
                ) + (databasesDir?.listFiles()?.filter { it.name.startsWith("androidx.work") }.orEmpty())
            },
            deleteDatabase = { file -> context?.deleteDatabase(file.name) ?: file.delete() }
        ))
    }

    /** The app's privacy-relevant configuration right now (endpoints, external services, toggles). */
    private fun privacyConfig(): org.ninelym.layla.privacy.PrivacyConfig {
        val endpoints = buildMap {
            org.ninelym.llm.LanguageModels.currentEndpoint().getOrNull()?.let { put("chat", it.config.baseUrl) }
            org.ninelym.llm.LanguageModels.currentMediaEndpoint().getOrNull()?.let { put("speech and image", it.config.baseUrl) }
            org.ninelym.llm.LanguageModels.currentVisionEndpoint().getOrNull()?.let { put("vision", it.config.baseUrl) }
        }
        val firebaseReady = context != null && org.ninelym.layla.auth.FirebaseConfiguration.problem(context) == null
        val services = buildList {
            if (authService.currentUser.value?.oauthProvider != null) {
                add(org.ninelym.layla.privacy.ThirdPartyService("Firebase Authentication", "Google account sign-in"))
            }
            if (cloudSyncService.isEnabled) {
                add(org.ninelym.layla.privacy.ThirdPartyService(
                    cloudSyncService.serverUrl?.let { "Sync server $it" } ?: "Firebase Firestore",
                    "Stores your synced data, end-to-end encrypted"
                ))
            }
            if (analyticsService.cloudAnalyticsEnabled) {
                add(org.ninelym.layla.privacy.ThirdPartyService("Firebase Analytics", "Usage events (you opted in)"))
            }
            if (firebaseReady) {
                add(org.ninelym.layla.privacy.ThirdPartyService("Firebase Cloud Messaging", "Registers this device for push notifications"))
            }
            if (billingService.billingState.value == org.ninelym.layla.billing.BillingState.CONNECTED ||
                billingService.billingState.value == org.ninelym.layla.billing.BillingState.PURCHASING) {
                add(org.ninelym.layla.privacy.ThirdPartyService("Google Play Billing", "Purchases and subscriptions"))
            }
        }
        return org.ninelym.layla.privacy.PrivacyConfig(
            modelEndpoints = endpoints,
            externalServices = services,
            syncEnabled = cloudSyncService.isEnabled,
            localAnalyticsEnabled = analyticsService.localAnalyticsEnabled
        )
    }

    /** A Firebase Analytics event/parameter name: letters, digits and underscores, at most 40 characters. */
    private fun firebaseName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9_]"), "_").let { if (it.firstOrNull()?.isLetter() == true) it else "e_$it" }.take(40)

    
    private var phase1Initialized = false
    private var phase2Initialized = false
    private var phase3Initialized = false
    private var phase4Initialized = false
    
    /**
     * Initialize Layla AI Assistant - Phase 1 Foundation
     */
    suspend fun initializePhase1(): Result<Unit> {
        return try {
            if (phase1Initialized) {
                return Result.success(Unit)
            }
            
            println("🚀 Initializing Layla AI Assistant - Phase 1 Foundation...")
            
            // Initialize authentication
            println("  → Initializing authentication service...")
            authService.initialize().getOrThrow()
            
            // Initialize inference service
            println("  → Initializing AI inference service...")
            inferenceService.initialize(InferenceConfig.default()).getOrThrow()
            
            // Request necessary permissions
            println("  → Requesting permissions...")
            fileAccessService.requestPermission(Permission.READ_MEDIA_IMAGES)
            fileAccessService.requestPermission(Permission.POST_NOTIFICATIONS)
            
            phase1Initialized = true
            
            println("✅ Phase 1 Foundation initialized successfully!")
            println()
            
            Result.success(Unit)
        } catch (e: Exception) {
            println("❌ Phase 1 initialization failed: ${e.message}")
            Result.failure(e)
        }
    }
    
    /**
     * Initialize Layla AI Assistant - Phase 2 Enhancement
     */
    suspend fun initializePhase2(): Result<Unit> {
        return try {
            if (!phase1Initialized) {
                println("⚠️  Phase 1 must be initialized first")
                initializePhase1().getOrThrow()
            }
            
            if (phase2Initialized) {
                return Result.success(Unit)
            }
            
            println("🚀 Initializing Layla AI Assistant - Phase 2 Enhancement...")
            
            // Initialize Stable Diffusion service
            println("  → Initializing Stable Diffusion service...")
            sdService.initialize().getOrThrow()
            
            // Initialize voice services
            println("  → Initializing voice input service...")
            voiceInputService.initialize().getOrThrow()
            println("  → Initializing voice output service...")
            voiceOutputService.initialize().getOrThrow()
            
            // Initialize enhanced character system
            println("  → Initializing enhanced character system...")
            characterService.initialize().getOrThrow()
            
            // Initialize Tasker plugin
            println("  → Initializing Tasker plugin service...")
            taskerService.initialize().getOrThrow()
            
            // Initialize calendar service
            println("  → Initializing calendar service...")
            // The calendar needs a runtime permission the user may not have granted yet
            calendarService.initialize()
                .onFailure { println("    calendar unavailable: ${it.message}") }
            
            // Initialize task manager
            println("  → Initializing enhanced task manager...")
            taskManagerService.initialize().getOrThrow()
            
            phase2Initialized = true
            
            println("✅ Phase 2 Enhancement initialized successfully!")
            println()
            
            Result.success(Unit)
        } catch (e: Exception) {
            println("❌ Phase 2 initialization failed: ${e.message}")
            Result.failure(e)
        }
    }
    
    /**
     * Initialize Layla AI Assistant - Phase 3 Integration
     */
    suspend fun initializePhase3(): Result<Unit> {
        return try {
            if (!phase2Initialized) {
                println("⚠️  Phase 2 must be initialized first")
                initializePhase2().getOrThrow()
            }
            
            if (phase3Initialized) {
                return Result.success(Unit)
            }
            
            println("🚀 Initializing Layla AI Assistant - Phase 3 Integration...")
            
            // Initialize Document Processing service
            println("  → Initializing document processing service...")
            // Document service doesn't need initialization, it's ready to use
            
            // Initialize Billing service
            println("  → Initializing billing service...")
            // Billing is optional: report whether Google Play Billing is actually available
            billingService.initialize()
                .onSuccess { println("    billing connected") }
                .onFailure { println("    billing unavailable: ${it.message}") }
            
            // Initialize Sharing service
            println("  → Initializing sharing service...")
            // Sharing service doesn't need initialization, it's ready to use
            
            // Initialize Advanced Tasker Workflow service
            println("  → Initializing advanced Tasker workflow service...")
            advancedWorkflowService.initialize()
                .onFailure { println("    stored workflows not loaded: ${it.message}") }
            
            // Initialize Cloud Sync service (optional)
            println("  → Initializing cloud sync service (optional)...")
            // Cloud sync is disabled by default for privacy
            // Users can opt-in later with cloudSyncService.setSyncEnabled(true)
            
            phase3Initialized = true
            
            println("✅ Phase 3 Integration initialized successfully!")
            println()
            
            Result.success(Unit)
        } catch (e: Exception) {
            println("❌ Phase 3 initialization failed: ${e.message}")
            Result.failure(e)
        }
    }
    
    /**
     * Initialize Layla AI Assistant - Phase 4 Polish & Scale
     */
    suspend fun initializePhase4(): Result<Unit> {
        return try {
            if (!phase3Initialized) {
                println("⚠️  Phase 3 must be initialized first")
                initializePhase3().getOrThrow()
            }
            
            if (phase4Initialized) {
                return Result.success(Unit)
            }
            
            println("🚀 Initializing Layla AI Assistant - Phase 4 Polish & Scale...")
            
            // Initialize Performance Optimization service
            println("  → Initializing performance optimization service...")
            performanceService.initialize()
            
            // Initialize Privacy Enhancement service
            println("  → Initializing privacy enhancement service...")
            privacyService.initialize()
            
            // Initialize Analytics & Monitoring service (privacy-respecting)
            println("  → Initializing analytics & monitoring service (privacy mode)...")
            analyticsService.initialize(privacyRespecting = true)
            
            phase4Initialized = true
            
            println("✅ Phase 4 Polish & Scale initialized successfully!")
            println()
            
            Result.success(Unit)
        } catch (e: Exception) {
            println("❌ Phase 4 initialization failed: ${e.message}")
            Result.failure(e)
        }
    }
    
    /**
     * Initialize all phases: 1, 2, 3, and 4
     */
    suspend fun initialize(): Result<Unit> {
        return try {
            initializePhase1().getOrThrow()
            initializePhase2().getOrThrow()
            initializePhase3().getOrThrow()
            initializePhase4().getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Start a chat conversation
     */
    suspend fun startChat(initialMessage: String? = null): String {
        val conversationId = chatService.createConversation()
        
        if (initialMessage != null) {
            chatService.sendMessage(conversationId, initialMessage)
        }
        
        return conversationId
    }
    
    /**
     * Send a message in the current conversation and return Layla's reply, as the model wrote it
     */
    suspend fun sendMessage(message: String): Result<String> =
        chatService.sendMessage(message).map { it.content }
    
    /**
     * Ask Layla directly and get the model's reply text
     */
    suspend fun reply(message: String): Result<String> =
        inferenceService.infer(message).map { it.text }
    
    /**
     * Remember text (text processing feature); returns the id of the stored memory
     */
    suspend fun rememberText(text: String, source: String? = null): Result<String> =
        textProcessingService.rememberText(text, sourceLabel = source).map { it.entry.id }

    /**
     * Ask the model about selected [text]; returns the model's answer.
     */
    suspend fun chatWithText(text: String): Result<String> = textProcessingService.askAboutText(text)
    
    /**
     * Sign in user
     */
    suspend fun signIn(email: String, password: String): Result<String> {
        val result = authService.signIn(email, password)
        return if (result.isSuccess) {
            val user = result.getOrThrow()
            Result.success("Signed in as ${user.email}")
        } else {
            Result.failure(result.exceptionOrNull() ?: Exception("Sign in failed"))
        }
    }
    
    /**
     * Shutdown Layla AI Assistant
     */
    fun shutdown() {
        println("🛑 Shutting down Layla AI Assistant...")

        // Let queued Room writes finish before the services stop and their databases close:
        // closing a database under an in-flight write can hang, and closing a write queue drops what's in it.
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(SHUTDOWN_FLUSH_TIMEOUT_MS) {
                runCatching { chatService.awaitLoaded(); chatService.flush() }
                runCatching { analyticsService.awaitLoaded(); analyticsService.flush() }
                runCatching { sharingService.awaitLoaded(); sharingService.flush() }
                runCatching { characterService.flush() }
                runCatching { documentService.awaitLoaded() }
            } ?: println("⚠️ Pending writes did not finish within ${SHUTDOWN_FLUSH_TIMEOUT_MS} ms; shutting down anyway")
        }

        // Shutdown Phase 1 services
        inferenceService.shutdown()
        chatService.shutdown()
        chatDatabase?.close()
        textProcessingService.shutdown()
        fileAccessService.shutdown()
        authService.shutdown()
        notificationService.shutdown()

        // Shutdown Phase 2 services
        voiceOutputService.shutdown()
        characterService.shutdown()
        
        // Shutdown Phase 3 services
        billingService.shutdown()
        documentService.shutdown()
        sharingService.shutdown()
        cloudSyncService.disconnect()
        analyticsService.shutdown()
        analyticsDatabase?.close()
        cognition.stop()
        cognition.stopMesh()
        
        phase1Initialized = false
        phase2Initialized = false
        phase3Initialized = false
        
        println("✅ Layla AI Assistant shut down successfully")
    }
    
    // ===== Phase 2 Service Accessors =====
    
    /**
     * Get Stable Diffusion service
     */
    fun getStableDiffusionService(): StableDiffusionService = sdService
    
    // ===== Phase 3 Service Accessors =====

    private companion object {
        /** How long [shutdown] waits for queued database writes before closing anyway. */
        const val SHUTDOWN_FLUSH_TIMEOUT_MS = 5_000L
    }
}

/**
 * Demo application for Layla AI Assistant Phase 1, 2, 3 & 4
 */
suspend fun main() {
    println("╔════════════════════════════════════════════════════════════════╗")
    println("║    Layla AI Assistant - Phase 1-4 Complete Demo              ║")
    println("║                                                                ║")
    println("║  Phase 1 Foundation:                                          ║")
    println("║  • LLaMA.cpp language model inference                         ║")
    println("║  • Multi-turn chat conversations                              ║")
    println("║  • System-wide text processing                                ║")
    println("║  • File access and document management                        ║")
    println("║  • Secure authentication                                       ║")
    println("║  • Advanced notification system                               ║")
    println("║                                                                ║")
    println("║  Phase 2 Enhancement:                                         ║")
    println("║  • Stable Diffusion image generation                          ║")
    println("║  • Voice input/output (STT/TTS)                               ║")
    println("║  • Enhanced character system with Live2D                      ║")
    println("║  • Tasker plugin integration                                  ║")
    println("║  • AI-powered calendar management                             ║")
    println("║  • Background task automation                                 ║")
    println("║                                                                ║")
    println("║  Phase 3 Integration:                                         ║")
    println("║  • Document processing (PDF, summarization)                   ║")
    println("║  • Billing & monetization                                     ║")
    println("║  • Advanced sharing features                                  ║")
    println("║  • AI-powered workflow automation                             ║")
    println("║  • Cloud sync (optional)                                      ║")
    println("║                                                                ║")
    println("║  Phase 4 Polish & Scale:                                      ║")
    println("║  • Performance optimization (memory, battery)                 ║")
    println("║  • Privacy enhancements (dashboard, audit)                    ║")
    println("║  • Analytics & monitoring (privacy-respecting)                ║")
    println("╚════════════════════════════════════════════════════════════════╝")
    println()
    
    val layla = LaylaAssistant()
    
    try {
        // Phase 1: Initialization
        println("📋 Phase 1: Initialization")
        println("─".repeat(60))
        layla.initialize().getOrThrow()
        
        // Phase 2: Authentication Demo
        println("📋 Phase 2: Authentication Demo")
        println("─".repeat(60))
        println("  Signing in user...")
        // Local accounts: create one if it doesn't exist yet, then sign in
        layla.authService.signUp("john.doe@example.com", "password123", "John Doe")
        val signInResult = layla.signIn("john.doe@example.com", "password123")
        if (signInResult.isSuccess) {
            println("  ✅ ${signInResult.getOrThrow()}")
        } else {
            println("  ❌ Sign in failed: ${signInResult.exceptionOrNull()?.message}")
        }
        println()
        
        // Phase 3: Chat Demo
        println("📋 Phase 3: Chat Conversation Demo")
        println("─".repeat(60))
        println("  Starting new conversation...")
        val conversationId = layla.startChat("Hello Layla! Can you help me understand quantum computing?")
        println("  Conversation: $conversationId")
        
        println("  Sending follow-up message...")
        layla.chatService.setActiveConversation(conversationId)
        val followUp = layla.sendMessage("What are qubits?")
        
        // Show what the model actually said (or why it couldn't)
        layla.chatService.getConversation(conversationId)?.messages?.forEach { msg ->
            val text = if (msg.error != null) "❌ ${msg.error}" else msg.content
            println("  ${msg.role.name.lowercase()}: $text")
        }
        println(if (followUp.isSuccess) "  ✅ Chat conversation completed" else "  ❌ Chat failed: ${followUp.exceptionOrNull()?.message}")
        println()
        
        // Phase 4: Text Processing Demo
        println("📋 Phase 4: Text Processing Demo")
        println("─".repeat(60))
        
        println("  Testing 'Remember This' feature...")
        val textToRemember = """
            Quantum computing uses quantum bits (qubits) that can exist in superposition,
            allowing them to process information in ways classical computers cannot.
        """.trimIndent()
        
        val rememberResult = layla.rememberText(textToRemember, "Wikipedia")
        if (rememberResult.isSuccess) {
            println("  ✅ Stored as memory ${rememberResult.getOrThrow()}")
        }
        
        println()
        println("  Testing 'Chat with Text' feature...")
        val selectedText = "Machine learning is a subset of artificial intelligence."
        val chatTextResult = layla.chatWithText(selectedText)
        if (chatTextResult.isSuccess) {
            println("  ✅ Layla: ${chatTextResult.getOrThrow()}")
        } else {
            println("  ❌ Chat with text failed: ${chatTextResult.exceptionOrNull()?.message}")
        }
        println()
        
        // Phase 5: Notification Demo
        println("📋 Phase 5: Notification System Demo")
        println("─".repeat(60))
        
        val notificationService = layla.notificationService
        
        println("  Showing AI response notification...")
        val question = "What is quantum computing?"
        layla.reply(question).onSuccess { answer ->
            notificationService.showAIResponseNotification(query = question, response = answer)
                .onSuccess { println("  ✅ Notification with the model's answer: ${answer.take(80)}") }
                .onFailure { println("  ❌ Notification failed: ${it.message}") }
        }.onFailure { println("  ❌ Model reply failed: ${it.message}") }
        println()
        
        // Phase 6: File Access Demo
        println("📋 Phase 6: File Access Demo")
        println("─".repeat(60))
        val fileAccess = layla.fileAccessService
        listOf(
            org.ninelym.layla.file.Permission.READ_MEDIA_IMAGES,
            org.ninelym.layla.file.Permission.POST_NOTIFICATIONS
        ).forEach { permission ->
            println("  ${permission.name}: ${if (fileAccess.isPermissionGranted(permission)) "granted" else "not granted"}")
        }
        println()
        
        // ===== PHASE 2 ENHANCEMENT DEMOS =====
        
        // Phase 7: Image Generation Demo
        println("📋 Phase 7: Stable Diffusion Image Generation Demo")
        println("─".repeat(60))
        
        val sdService = layla.getStableDiffusionService()
        println("  Generating image from prompt...")
        val imagePrompt = "A serene mountain landscape at sunset with aurora borealis"
        val imageResult = sdService.generateImage(imagePrompt)
        if (imageResult.isSuccess) {
            val image = imageResult.getOrThrow()
            println("  ✅ Image generated: ${image.id}")
            println("     Prompt: ${image.prompt.take(50)}...")
            println("     Model: ${image.model}")
        }
        println()
        
        // Phase 8: Voice I/O Demo
        println("📋 Phase 8: Voice Input/Output Demo")
        println("─".repeat(60))
        
        val voiceInput = layla.voiceInputService
        val voiceOutput = layla.voiceOutputService
        
        println("  Starting voice recording...")
        val recordSession = voiceInput.startRecording()
        if (recordSession.isSuccess) {
            println("  ✅ Recording session: ${recordSession.getOrThrow()}")
            delay(1000)
            val transcript = voiceInput.stopRecording(recordSession.getOrThrow())
            if (transcript.isSuccess) {
                val heard = transcript.getOrThrow().text
                println("  ✅ Transcribed: \"$heard\"")
                
                // Speak Layla's model-generated reply to what was heard
                layla.reply(heard).onSuccess { answer ->
                    println("  Speaking response: $answer")
                    voiceOutput.speak(answer)
                        .onSuccess { println("  ✅ Voice output completed") }
                        .onFailure { println("  ❌ Voice output failed: ${it.message}") }
                }.onFailure { println("  ❌ Model reply failed: ${it.message}") }
            } else {
                println("  ❌ Transcription failed: ${transcript.exceptionOrNull()?.message}")
            }
        }
        println()
        
        // Phase 9: Enhanced Character System Demo
        println("📋 Phase 9: Enhanced Character System Demo")
        println("─".repeat(60))
        
        val characterService = layla.characterService
        
        println("  Setting active character...")
        characterService.setActiveCharacter("creative")
            .onSuccess { println("  ✅ Active character: ${characterService.getActiveCharacter()}") }
            .onFailure { println("  ❌ Could not set character: ${it.message}") }
        
        println("  Syncing expression with a model-generated line...")
        layla.reply("Say one excited sentence about painting.").onSuccess { line ->
            characterService.syncWithSpeech("creative", line)
                .onSuccess { println("  ✅ \"$line\" -> expression chosen by the model") }
                .onFailure { println("  ❌ Expression sync failed: ${it.message}") }
        }.onFailure { println("  ❌ Model reply failed: ${it.message}") }
        
        println("  Available characters:")
        characterService.getAvailableCharacters().forEach { char ->
            println("     • ${char.name} - ${char.description}")
        }
        println()
        
        // Phase 10: Tasker Plugin Demo
        println("📋 Phase 10: Tasker Plugin Integration Demo")
        println("─".repeat(60))
        
        val taskerService = layla.taskerService
        
        println("  Executing AI inference action...")
        val actionResult = taskerService.executeAction(
            "ai_inference",
            mapOf("prompt" to "Summarize the benefits of automation")
        )
        if (actionResult.isSuccess) {
            println("  ✅ Action result: ${actionResult.getOrThrow()}")
        }
        
        println("  Background inference task...")
        val bgInference = taskerService.inferInBackground(
            "What are the best practices for mobile AI?",
            priority = org.ninelym.layla.tasker.InferencePriority.HIGH
        )
        if (bgInference.isSuccess) {
            println("  ✅ Background task completed")
        }
        println()
        
        // Phase 11: Calendar Integration Demo
        println("📋 Phase 11: Calendar Integration Demo")
        println("─".repeat(60))
        
        val calendarService = layla.calendarService
        
        println("  Creating event from natural language...")
        val eventDesc = "Team meeting tomorrow at 2pm for 1 hour to discuss project roadmap"
        val eventResult = calendarService.createEventFromNaturalLanguage(eventDesc)
        if (eventResult.isSuccess) {
            val event = eventResult.getOrThrow()
            println("  ✅ Event created: ${event.title}")
        }
        
        println("  Getting upcoming events...")
        calendarService.getUpcomingEvents(5)
            .onSuccess { println("  ✅ Found ${it.size} upcoming events") }
            .onFailure { println("  ❌ Calendar: ${it.message}") }
        println()
        
        // Phase 12: Task Manager Demo
        println("📋 Phase 12: Background Task Manager Demo")
        println("─".repeat(60))
        
        val taskManager = layla.taskManagerService
        
        println("  Scheduling background tasks...")
        val task1 = taskManager.scheduleTask(
            name = "Process documents",
            priority = org.ninelym.layla.taskmgr.TaskPriority.HIGH
        ) {
            org.ninelym.layla.taskmgr.TaskResult(true, "Processed 50 documents")
        }
        
        val task2 = taskManager.scheduleTask(
            name = "Sync data",
            priority = org.ninelym.layla.taskmgr.TaskPriority.NORMAL,
            recurring = true,
            interval = 3600000L // 1 hour
        ) {
            org.ninelym.layla.taskmgr.TaskResult(true, "Data synchronized")
        }
        
        if (task1.isSuccess && task2.isSuccess) {
            println("  ✅ Tasks scheduled: ${task1.getOrThrow()}, ${task2.getOrThrow()}")
        }
        
        val queueStats = taskManager.getQueueStatistics()
        println("  Queue statistics:")
        println("     Total tasks: ${queueStats.totalTasks}")
        println("     Queued: ${queueStats.queuedTasks}")
        println("     Running: ${queueStats.runningTasks}")
        println()
        
        // Phase 13: Document Processing Demo
        println("📋 Phase 13: Document Processing Demo")
        println("─".repeat(60))
        
        val docService = layla.documentService
        
        println("  Loading a document...")
        val docResult = docService.loadDocument("/tmp/sample.txt")
        if (docResult.isSuccess) {
            val doc = docResult.getOrThrow()
            println("  ✅ Document loaded: ${doc.fileName}")
            
            println("  Summarizing document...")
            val summaryResult = docService.summarizeDocument(doc.id)
            if (summaryResult.isSuccess) {
                val summary = summaryResult.getOrThrow()
                println("  ✅ Summary generated (${summary.wordCount} words)")
            }
            
            println("  Asking question about document...")
            val answerResult = docService.askQuestion(doc.id, "What is the main topic?")
            if (answerResult.isSuccess) {
                val answer = answerResult.getOrThrow()
                println("  ✅ Answer: ${answer.answer}")
            }
        }
        println()
        
        // Phase 14: Billing Demo
        println("📋 Phase 14: Billing & Monetization Demo")
        println("─".repeat(60))
        
        val billing = layla.billingService
        
        println("  Loading available products...")
        val products = billing.products.value
        println("  ✅ Found ${products.size} products")
        products.forEach { product ->
            println("     • ${product.title}: ${product.price}")
        }
        
        println("  Checking premium subscription...")
        val hasPremium = billing.hasPremiumSubscription()
        println("  Premium status: ${if (hasPremium) "Active" else "Inactive"}")
        println()
        
        // Phase 15: Sharing Demo
        println("📋 Phase 15: Advanced Sharing Demo")
        println("─".repeat(60))
        
        val sharing = layla.sharingService
        
        println("  Sharing conversation...")
        val shareResult = sharing.shareText(
            text = "This is an AI-generated conversation",
            title = "Layla Conversation",
            format = org.ninelym.layla.sharing.ShareFormat.MARKDOWN
        )
        if (shareResult.isSuccess) {
            println("  ✅ Content shared successfully")
        }
        
        println("  Exporting conversation to JSON...")
        val exportResult = sharing.exportConversation(
            conversationId = "conv_123",
            format = org.ninelym.layla.sharing.ExportFormat.JSON
        )
        if (exportResult.isSuccess) {
            val file = exportResult.getOrThrow()
            println("  ✅ Exported to: ${file.absolutePath}")
        }
        println()
        
        // Phase 16: Advanced Workflow Demo
        println("📋 Phase 16: Advanced Tasker Workflows Demo")
        println("─".repeat(60))
        
        val advWorkflow = layla.advancedWorkflowService
        
        println("  Creating AI-powered workflow...")
        val workflow = advWorkflow.createWorkflow(
            name = "Morning Routine",
            description = "Automated morning tasks with AI decisions",
            steps = listOf(
                org.ninelym.layla.tasker.WorkflowStep(
                    id = "step1",
                    name = "Check weather",
                    action = org.ninelym.layla.tasker.WorkflowAction.AIInference("What's the weather?")
                ),
                org.ninelym.layla.tasker.WorkflowStep(
                    id = "step2",
                    name = "Send notification",
                    action = org.ninelym.layla.tasker.WorkflowAction.SendNotification("Good morning!")
                )
            )
        )
        println("  ✅ Workflow created: ${workflow.name}")
        
        println("  Executing workflow...")
        val execResult = advWorkflow.executeWorkflow(workflow.id)
        if (execResult.isSuccess) {
            val execution = execResult.getOrThrow()
            println("  ✅ Workflow completed: ${execution.status}")
        }
        println()
        
        // Phase 17: Cloud Sync Demo (Optional)
        println("📋 Phase 17: Cloud Sync Demo (Optional)")
        println("─".repeat(60))
        
        val cloudSync = layla.cloudSyncService
        
        println("  Cloud sync is disabled by default for privacy")
        val syncStats = cloudSync.getSyncStatistics()
        println("  Sync enabled: ${syncStats.enabled}")
        println("  Devices synced: ${syncStats.deviceCount}")
        println("  Pending operations: ${syncStats.pendingOperations}")
        println()
        
        // Phase 19: Performance Optimization Demo
        println("📋 Phase 19: Performance Optimization Demo")
        println("─".repeat(60))
        
        val performanceService = layla.performanceService
        
        // Measure performance of an operation
        val perfResult = performanceService.measurePerformance("test_operation") {
            Thread.sleep(50)
            "Operation completed"
        }
        println("  Performance measurement:")
        println("    Operation: ${perfResult.operationName}")
        println("    Execution time: ${perfResult.executionTimeMs}ms")
        println("    Memory delta: ${perfResult.memoryDeltaBytes / 1024}KB")
        
        // Get current performance metrics
        val metrics = performanceService.performanceMetrics.value
        println("  Current metrics:")
        println("    Memory usage: ${metrics.memoryUsageMB}MB (${metrics.memoryUsagePercent.toInt()}%)")
        println("    Cache size: ${metrics.cacheSize} entries")
        println("    Uptime: ${metrics.uptimeMs / 1000}s")
        
        // Get optimization suggestions
        val suggestions = performanceService.optimizationSuggestions.value
        if (suggestions.isNotEmpty()) {
            println("  Optimization suggestions:")
            suggestions.take(3).forEach { suggestion ->
                println("    ${suggestion.priority}: ${suggestion.title}")
            }
        }
        println()
        
        // Phase 20: Privacy Enhancement Demo
        println("📋 Phase 20: Privacy Enhancement Demo")
        println("─".repeat(60))
        
        val privacyService = layla.privacyService
        
        // Get privacy dashboard
        val dashboard = privacyService.getPrivacyDashboard()
        println("  Privacy dashboard:")
        println("    Total data points: ${dashboard.totalDataPoints}")
        println("    Privacy score: ${dashboard.privacyScore}/100")
        println("    Data by category:")
        dashboard.dataByCategory.entries.take(3).forEach { (category, count) ->
            println("      $category: $count entries")
        }
        
        // Get privacy compliance report
        val compliance = privacyService.analyzePrivacyCompliance()
        println("  Privacy compliance:")
        println("    Compliance score: ${compliance.complianceScore}/100")
        println("    Issues found: ${compliance.issues.size}")
        println("    Recommendations: ${compliance.recommendations.size}")
        
        // Demonstrate differential privacy
        val originalValue = 1000
        val privatizedValue = privacyService.applyDifferentialPrivacy(originalValue.toDouble())
        println("  Differential privacy:")
        println("    Original value: $originalValue")
        println("    Privatized value: ${"%.0f".format(privatizedValue)}")
        println()
        
        // Phase 21: Analytics & Monitoring Demo
        println("📋 Phase 21: Analytics & Monitoring Demo")
        println("─".repeat(60))
        
        val analyticsService = layla.analyticsService
        
        // Track some events
        analyticsService.trackEvent("demo_completed")
        analyticsService.trackFeatureUsage("phase_4_demo", 500L)
        
        // Get health dashboard
        val healthDashboard = analyticsService.getHealthDashboard()
        println("  System health:")
        println("    Status: ${healthDashboard.systemStatus}")
        println("    Uptime: ${healthDashboard.uptime / 1000}s")
        println("    Total events: ${healthDashboard.totalEvents}")
        println("    Total errors: ${healthDashboard.totalErrors}")
        println("    Error rate: ${"%.2f".format(healthDashboard.errorRate * 100)}%")
        println("    Avg response time: ${healthDashboard.avgResponseTime}ms")
        println("    Memory healthy: ${healthDashboard.memoryHealthy}")
        println("    Performance healthy: ${healthDashboard.performanceHealthy}")
        
        // Get usage report
        val usageReport = analyticsService.getUsageReport()
        println("  Usage report:")
        println("    Total events: ${usageReport.totalEvents}")
        println("    Total sessions: ${usageReport.totalSessions}")
        println("    Top features:")
        usageReport.topFeatures.entries.take(3).forEach { (feature, count) ->
            println("      $feature: $count uses")
        }
        println()
        
        
        // Each step above reports its own outcome; nothing here claims success it didn't observe
        println("Demo finished. See the ✅/❌ lines above for what actually worked in this environment.")
        
    } catch (e: Exception) {
        println("❌ Demo failed: ${e.message}")
        e.printStackTrace()
    } finally {
        layla.shutdown()
    }
}
