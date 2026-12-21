package org.ninelym.togai.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import org.ninelym.togai.ui.account.AccountScreen
import org.ninelym.togai.ui.avatar.AvatarScreen
import org.ninelym.togai.ui.billing.BillingScreen
import org.ninelym.togai.ui.chat.ChatScreen
import org.ninelym.togai.ui.documents.DocumentsScreen
import org.ninelym.togai.ui.image.ImageScreen
import org.ninelym.togai.ui.integrations.DeviceIntegrationsScreen
import org.ninelym.togai.ui.memory.MemoriesRoute
import org.ninelym.togai.ui.privacy.PrivacyScreen
import org.ninelym.togai.ui.settings.ModelSettingsScreen
import org.ninelym.togai.ui.status.StatusScreen

/** What the app shell gives each screen. */
class ScreenContext(
    /** Opens the navigation drawer (screens show a menu button in their top bar that calls this). */
    val openDrawer: () -> Unit,
    /** Switches to the destination with [route]. */
    val navigate: (route: String) -> Unit
)

/**
 * One top-level screen of the app, listed in the navigation drawer. Each screen draws its own
 * Scaffold and top bar.
 */
class AppDestination(
    /** Unique, stable id (saved across process death). */
    val route: String,
    /** Label in the navigation drawer. */
    val label: String,
    /** Icon in the navigation drawer. */
    val icon: ImageVector,
    /** The screen. */
    val content: @Composable (ScreenContext) -> Unit
)

/**
 * The app's screens, in drawer order. To add a screen, append one [AppDestination] to [all];
 * the shell in [org.ninelym.togai.MainActivity] needs no other change.
 */
object AppDestinations {
    /** Chat with the characters. */
    val Chat = AppDestination("chat", "Chat", Icons.Filled.Email) { ChatScreen(it) }

    /** The user's saved memories: search, edit, delete. */
    val Memories = AppDestination("memories", "Memories", Icons.Filled.Star) { MemoriesRoute(it) }

    /** Model endpoint settings. */
    val Models = AppDestination("models", "Model settings", Icons.Filled.Settings) { ModelSettingsScreen(it) }

    /** Measured state of the app's models and native libraries. */
    val Status = AppDestination("status", "Status", Icons.Filled.Info) { StatusScreen(it) }

    /** Sign-in (local, Google, biometric lock) and cloud-sync setup. */
    val Account = AppDestination("account", "Account", Icons.Filled.AccountCircle) { AccountScreen(it) }

    /** Google Play subscriptions and purchases. */
    val Billing = AppDestination("billing", "Subscription", Icons.Filled.ShoppingCart) { BillingScreen(it) }

    /** Privacy dashboard: data flows, stored data, export/delete, analytics and battery. */
    val Privacy = AppDestination("privacy", "Privacy", Icons.Filled.Lock) { PrivacyScreen(it) }

    /** Permissions and settings of the device integrations (screen, notifications, usage, Termux, folders). */
    val DeviceIntegrations = AppDestination("device_integrations", "Device integrations", Icons.Filled.Build) { DeviceIntegrationsScreen(it) }

    /** Documents: open a PDF, text or Word file, read it, summarize it and ask about it. */
    val Documents = AppDestination("documents", "Documents", Icons.AutoMirrored.Filled.List) { DocumentsScreen(it) }

    /** Image generation with the served diffusion model. */
    val Images = AppDestination("images", "Images", Icons.Filled.Star) { ImageScreen(it) }

    /** The characters' animated avatars. */
    val Avatar = AppDestination("avatar", "Characters", Icons.Filled.Face) { AvatarScreen(it) }

    /** Device calendar: upcoming events, natural-language events, free-time search. */
    val Calendar = AppDestination("calendar", "Calendar", Icons.Filled.DateRange) { org.ninelym.togai.ui.calendar.CalendarScreen(it) }

    /** Background tasks (in-process and WorkManager). */
    val Tasks = AppDestination("tasks", "Background tasks", Icons.Filled.List) { org.ninelym.togai.ui.tasks.TasksScreen(it) }

    /** AI workflows: presets, schedules, run history. */
    val Workflows = AppDestination("workflows", "Workflows", Icons.Filled.PlayArrow) { org.ninelym.togai.ui.tasks.WorkflowsScreen(it) }

    /** The cognitive engine: statistics, hypergraph browser, Mesh API server. */
    val Engine = AppDestination("engine", "Cognitive engine", Icons.Filled.Share) { org.ninelym.togai.ui.engine.EngineScreen(it) }

    /** Every destination, in drawer order. */
    val all: List<AppDestination> = listOf(
        Chat, Avatar, Memories, Documents, Images, Calendar, Tasks, Workflows, Engine,
        Models, Account, Billing, Privacy, DeviceIntegrations, Status
    )

    /** The screen the app opens on. */
    val start: AppDestination get() = all.first()

    /** The destination with [route], or [start] if there is none (e.g. a route removed since it was saved). */
    fun find(route: String?): AppDestination = all.firstOrNull { it.route == route } ?: start
}
