package org.ninelym.togai.integration

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.ninelym.togai.util.ErrorHandler
import java.util.*

/**
 * System Intelligence Service for Togai+
 *
 * Provides deep Android system integration for:
 * - Screen context understanding (current app, UI elements, text)
 * - OCR-like text extraction from any screen
 * - Now Playing media detection
 * - App usage prediction based on patterns
 * - Real-time screen change observation
 *
 * Requires Accessibility Service permission.
 */
class SystemIntelligenceService : AccessibilityService() {

    companion object {
        private const val TAG = "SystemIntelligence"

        /** Preference file shared with the Device integrations screen. */
        const val PREFS = "device_integrations"

        /** Preference: whether the chat may include what is on the user's screen. */
        const val PREF_SCREEN_CONTEXT_IN_CHAT = "screen_context_in_chat"

        /** A captured screen older than this is not offered to the chat. */
        private const val SCREEN_CONTEXT_MAX_AGE_MS = 10 * 60 * 1000L
        private const val SCREEN_CONTEXT_MAX_CHARS = 2000
        private const val CAPTURE_INTERVAL_MS = 500L

        // Singleton reference for external access
        @Volatile
        private var instance: SystemIntelligenceService? = null

        /** The running accessibility service, or null when the user hasn't enabled it. */
        fun getInstance(): SystemIntelligenceService? = instance

        /**
         * Check if accessibility service is enabled
         */
        fun isServiceEnabled(context: Context): Boolean {
            val serviceName = ComponentName(context, SystemIntelligenceService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            return enabledServices.split(':').any {
                ComponentName.unflattenFromString(it) == serviceName
            }
        }

        /**
         * Open accessibility settings
         */
        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        /**
         * Whether the user granted usage access (the PACKAGE_USAGE_STATS app-op) to this app.
         */
        fun hasUsageStatsPermission(context: Context): Boolean {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            return if (mode == AppOpsManager.MODE_DEFAULT) {
                context.checkCallingOrSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
            } else {
                mode == AppOpsManager.MODE_ALLOWED
            }
        }

        /**
         * Open usage stats settings
         */
        fun openUsageStatsSettings(context: Context) {
            val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        /** Whether the user allowed the chat to include their screen ([PREF_SCREEN_CONTEXT_IN_CHAT]). */
        fun isScreenContextInChatEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_SCREEN_CONTEXT_IN_CHAT, false)

        /** Turn including the screen in the chat on or off. */
        fun setScreenContextInChatEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_SCREEN_CONTEXT_IN_CHAT, enabled).apply()
        }

        /**
         * Text describing the last screen the user looked at in another app, for the chat prompt.
         * Null unless the user enabled "Use screen context in chat", the accessibility service is
         * running and a screen of another app was captured in the last ten minutes.
         */
        fun screenContextForPrompt(): String? {
            val service = instance ?: return null
            if (!isScreenContextInChatEnabled(service)) return null
            val content = service.lastForeignScreen ?: return null
            if (System.currentTimeMillis() - content.timestamp > SCREEN_CONTEXT_MAX_AGE_MS) return null
            return formatForPrompt(content, service.appLabel(content.packageName))
        }

        /** The prompt block for [content]; [appLabel] is the app's user-visible name when known. */
        internal fun formatForPrompt(content: ScreenContent, appLabel: String?): String? {
            val text = content.textContent.map { it.text.trim() }.filter { it.isNotEmpty() }.distinct()
                .joinToString("\n").take(SCREEN_CONTEXT_MAX_CHARS)
            if (text.isBlank()) return null
            return buildString {
                append("The user's screen (app: ${appLabel ?: content.packageName}")
                content.windowTitle?.let { append(", window: $it") }
                appendLine(") shows:")
                append(text)
            }
        }
    }

    // ========== Data Classes ==========

    /**
     * Screen content snapshot
     */
    data class ScreenContent(
        val packageName: String,
        val activityName: String?,
        val windowTitle: String?,
        val textContent: List<TextElement>,
        val interactiveElements: List<UIElement>,
        val timestamp: Long = System.currentTimeMillis()
    ) {
        val allText: String get() = textContent.joinToString("\n") { it.text }

        val summary: String get() = buildString {
            appendLine("App: $packageName")
            if (windowTitle != null) appendLine("Window: $windowTitle")
            appendLine("Text elements: ${textContent.size}")
            appendLine("Interactive elements: ${interactiveElements.size}")
        }
    }

    /**
     * Text element on screen
     */
    data class TextElement(
        val text: String,
        val bounds: Rect?,
        val className: String?,
        val isHeading: Boolean = false,
        val isEditable: Boolean = false
    )

    /**
     * Interactive UI element
     */
    data class UIElement(
        val text: String?,
        val contentDescription: String?,
        val className: String?,
        val bounds: Rect?,
        val isClickable: Boolean,
        val isScrollable: Boolean,
        val isCheckable: Boolean,
        val isChecked: Boolean = false
    ) {
        val label: String get() = text ?: contentDescription ?: className ?: "Unknown"
    }

    /**
     * Media information
     */
    data class MediaInfo(
        val title: String?,
        val artist: String?,
        val album: String?,
        val packageName: String?,
        val isPlaying: Boolean,
        val duration: Long?,
        val position: Long?
    ) {
        override fun toString(): String = buildString {
            if (title != null) append("\"$title\"")
            if (artist != null) append(" by $artist")
            if (album != null) append(" ($album)")
            append(if (isPlaying) " [Playing]" else " [Paused]")
        }
    }

    /**
     * App prediction
     */
    data class AppPrediction(
        val packageName: String,
        val appName: String,
        val confidence: Float,
        val reason: PredictionReason,
        val lastUsed: Long?
    )

    enum class PredictionReason {
        TIME_PATTERN,      // Used frequently at this time
        RECENT_USE,        // Recently used
        FREQUENT_USE,      // Most frequently used
        SEQUENCE_PATTERN,  // Often used after current app
        CONTEXT_MATCH      // Matches current context
    }

    // ========== State ==========

    private val _screenContent = MutableStateFlow<ScreenContent?>(null)
    val screenContent: StateFlow<ScreenContent?> = _screenContent.asStateFlow()

    private val _screenChanges = MutableSharedFlow<ScreenContent>(replay = 1, extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private var currentPackage: String = ""
    private var currentActivity: String? = null
    private var lastCaptureAt = 0L

    /** The most recent capture of a screen that is not this app's own (null before the first). */
    @Volatile
    var lastForeignScreen: ScreenContent? = null
        private set

    private fun appLabel(packageName: String): String? = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    // ========== Lifecycle ==========

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        // Configure service
        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 100
        }

        ErrorHandler.logInfo(TAG, "System Intelligence Service connected")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        ErrorHandler.logInfo(TAG, "System Intelligence Service destroyed")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                currentPackage = event.packageName?.toString() ?: ""
                currentActivity = event.className?.toString()
                captureScreen()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Content changes arrive in bursts; capture at most every CAPTURE_INTERVAL_MS
                val now = System.currentTimeMillis()
                if (now - lastCaptureAt >= CAPTURE_INTERVAL_MS) captureScreen()
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                // Could track focus changes if needed
            }
        }
    }

    override fun onInterrupt() {
        ErrorHandler.logDebug(TAG, "Service interrupted")
    }

    // ========== Screen Capture ==========

    /**
     * Capture current screen content
     */
    private fun captureScreen() {
        lastCaptureAt = System.currentTimeMillis()
        val rootNode = rootInActiveWindow ?: return

        try {
            val textElements = mutableListOf<TextElement>()
            val interactiveElements = mutableListOf<UIElement>()
            var windowTitle: String? = null

            // Traverse the accessibility tree
            traverseNode(rootNode, textElements, interactiveElements)

            // Try to get window title
            windowTitle = rootNode.findAccessibilityNodeInfosByViewId(
                "$currentPackage:id/action_bar_title"
            ).firstOrNull()?.text?.toString()
                ?: rootNode.findAccessibilityNodeInfosByViewId(
                    "$currentPackage:id/toolbar_title"
                ).firstOrNull()?.text?.toString()

            val content = ScreenContent(
                packageName = currentPackage,
                activityName = currentActivity,
                windowTitle = windowTitle,
                textContent = textElements,
                interactiveElements = interactiveElements
            )

            _screenContent.value = content
            if (content.packageName.isNotEmpty() && content.packageName != packageName) {
                lastForeignScreen = content
            }
            _screenChanges.tryEmit(content)

        } catch (e: Exception) {
            ErrorHandler.logError(TAG, "Error capturing screen", e)
        } finally {
            rootNode.recycle()
        }
    }

    /**
     * Traverse accessibility node tree
     */
    private fun traverseNode(
        node: AccessibilityNodeInfo,
        textElements: MutableList<TextElement>,
        interactiveElements: MutableList<UIElement>,
        depth: Int = 0
    ) {
        if (depth > 30) return // Prevent infinite recursion

        // Extract text
        val text = node.text?.toString()
        val contentDesc = node.contentDescription?.toString()
        val hasText = !text.isNullOrBlank() || !contentDesc.isNullOrBlank()

        if (hasText) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            val displayText = text ?: contentDesc ?: ""

            if (displayText.isNotBlank()) {
                textElements.add(
                    TextElement(
                        text = displayText,
                        bounds = bounds,
                        className = node.className?.toString(),
                        isHeading = node.isHeading,
                        isEditable = node.isEditable
                    )
                )
            }
        }

        // Extract interactive elements
        if (node.isClickable || node.isScrollable || node.isCheckable) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            interactiveElements.add(
                UIElement(
                    text = text,
                    contentDescription = contentDesc,
                    className = node.className?.toString(),
                    bounds = bounds,
                    isClickable = node.isClickable,
                    isScrollable = node.isScrollable,
                    isCheckable = node.isCheckable,
                    isChecked = node.isChecked
                )
            )
        }

        // Recurse into children
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            traverseNode(child, textElements, interactiveElements, depth + 1)
            child.recycle()
        }
    }

    // ========== Public API ==========

    /**
     * Get current screen content
     */
    fun getScreenContent(): ScreenContent? {
        captureScreen()
        return _screenContent.value
    }

    /**
     * Extract all text from current screen
     */
    fun extractTextFromScreen(): String {
        val content = getScreenContent() ?: return ""
        return content.allText
    }

    /**
     * Get screen context summary, or null when no screen content is available
     */
    fun getScreenContext(): String? = getScreenContent()?.summary

    /**
     * Observe screen changes
     */
    fun observeScreenChanges(): Flow<ScreenContent> = _screenChanges.asSharedFlow()

    /**
     * Find text on screen
     */
    fun findText(query: String, ignoreCase: Boolean = true): List<TextElement> {
        val content = _screenContent.value ?: return emptyList()
        return content.textContent.filter {
            it.text.contains(query, ignoreCase)
        }
    }

    /**
     * Find clickable elements
     */
    fun findClickableElements(labelContains: String? = null): List<UIElement> {
        val content = _screenContent.value ?: return emptyList()
        return content.interactiveElements.filter { element ->
            element.isClickable && (labelContains == null ||
                    element.label.contains(labelContains, ignoreCase = true))
        }
    }

    /**
     * Get current app info
     */
    fun getCurrentApp(): Pair<String, String?> {
        return currentPackage to currentActivity
    }

    // ========== Media Detection ==========

    /**
     * The media session currently playing (or the most recent one), read through
     * [TogaiNotificationListener]. Fails with [SecurityException] when notification access is
     * not granted; succeeds with null when no app has an active media session.
     */
    fun getCurrentMediaInfo(): Result<MediaInfo?> = MediaSessionReader.currentMedia(this)

    /**
     * Check if media is currently playing
     */
    fun isMediaPlaying(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.isMusicActive
    }

    // ========== App Prediction ==========

    /**
     * Apps the user is likely to open next, ranked from the last seven days of usage statistics.
     * Fails when usage access is not granted.
     */
    fun getPredictedApps(limit: Int = 5): Result<List<AppPrediction>> = UsagePredictor.predict(this, limit)

    // ========== Actions ==========

    /**
     * Click on an element by text
     */
    fun clickByText(text: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        try {
            val nodes = rootNode.findAccessibilityNodeInfosByText(text)
            for (node in nodes) {
                if (node.isClickable) {
                    val result = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    node.recycle()
                    if (result) return true
                }
                node.recycle()
            }
        } finally {
            rootNode.recycle()
        }

        return false
    }

    /**
     * Scroll in a direction
     */
    fun scroll(forward: Boolean = true): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        try {
            val scrollables = mutableListOf<AccessibilityNodeInfo>()
            findScrollables(rootNode, scrollables)

            for (node in scrollables) {
                val action = if (forward)
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD

                if (node.performAction(action)) {
                    scrollables.forEach { it.recycle() }
                    return true
                }
            }

            scrollables.forEach { it.recycle() }
        } finally {
            rootNode.recycle()
        }

        return false
    }

    private fun findScrollables(
        node: AccessibilityNodeInfo,
        result: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isScrollable) {
            result.add(AccessibilityNodeInfo.obtain(node))
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findScrollables(child, result)
            child.recycle()
        }
    }

    /**
     * Go back
     */
    fun goBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * Go home
     */
    fun goHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * Open recent apps
     */
    fun openRecents(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_RECENTS)
    }

    /**
     * Open notifications
     */
    fun openNotifications(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    }

    /**
     * Take screenshot (Android 9+)
     */
    fun takeScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }
}

/**
 * Helper class for accessing System Intelligence without service instance
 */
class SystemIntelligenceHelper(private val context: Context) {

    val isServiceEnabled: Boolean
        get() = SystemIntelligenceService.isServiceEnabled(context)

    val hasUsageStatsPermission: Boolean
        get() = SystemIntelligenceService.hasUsageStatsPermission(context)

    val service: SystemIntelligenceService?
        get() = SystemIntelligenceService.getInstance()

    fun openAccessibilitySettings() {
        SystemIntelligenceService.openAccessibilitySettings(context)
    }

    fun openUsageStatsSettings() {
        SystemIntelligenceService.openUsageStatsSettings(context)
    }

    fun getScreenContent(): SystemIntelligenceService.ScreenContent? {
        return service?.getScreenContent()
    }

    fun extractText(): String {
        return service?.extractTextFromScreen() ?: ""
    }

    /** See [SystemIntelligenceService.getCurrentMediaInfo]; works without the accessibility service. */
    fun getCurrentMedia(): Result<SystemIntelligenceService.MediaInfo?> = MediaSessionReader.currentMedia(context)

    /** See [SystemIntelligenceService.getPredictedApps]; works without the accessibility service. */
    fun getPredictedApps(limit: Int = 5): Result<List<SystemIntelligenceService.AppPrediction>> =
        UsagePredictor.predict(context, limit)

    fun observeScreen(): Flow<SystemIntelligenceService.ScreenContent>? {
        return service?.observeScreenChanges()
    }
}

/**
 * What the user was looking at in another app, as a block of text for the chat's system prompt,
 * or null when the user has not enabled "Use screen context in chat" (Device integrations), the
 * accessibility service is not running, or no recent screen was captured. See
 * [SystemIntelligenceService.screenContextForPrompt].
 */
fun screenContextForPrompt(): String? = SystemIntelligenceService.screenContextForPrompt()
