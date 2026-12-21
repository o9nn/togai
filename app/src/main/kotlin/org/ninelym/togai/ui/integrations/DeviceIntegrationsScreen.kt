package org.ninelym.togai.ui.integrations

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import org.ninelym.togai.integration.SystemIntelligenceService
import org.ninelym.togai.integration.TermuxIntegrationService
import org.ninelym.togai.integration.TogaiNotificationListener
import org.ninelym.togai.integration.TotalCommanderService
import org.ninelym.togai.ui.ScreenContext

/**
 * The real state of every device integration permission, read from the system.
 *
 * @property accessibilityEnabled the System Intelligence accessibility service is enabled.
 * @property notificationAccess Togai's notification listener is enabled (Now Playing).
 * @property usageAccess usage access is granted (app predictions).
 * @property screenContextInChat the user lets the chat include their screen.
 * @property termuxInstalled Termux is installed.
 * @property termuxPermission the Termux RUN_COMMAND permission is granted.
 * @property totalCommanderInstalled Total Commander is installed.
 * @property pickedFolders folders picked for file operations whose permission is still held.
 */
data class DeviceIntegrationState(
    val accessibilityEnabled: Boolean,
    val notificationAccess: Boolean,
    val usageAccess: Boolean,
    val screenContextInChat: Boolean,
    val termuxInstalled: Boolean,
    val termuxPermission: Boolean,
    val totalCommanderInstalled: Boolean,
    val pickedFolders: List<Uri>
) {
    companion object {
        /** Read the current state from the system. */
        fun read(context: Context): DeviceIntegrationState {
            val termux = TermuxIntegrationService.getInstance(context).checkTermuxStatus()
            val tc = TotalCommanderService.getInstance(context)
            return DeviceIntegrationState(
                accessibilityEnabled = SystemIntelligenceService.isServiceEnabled(context),
                notificationAccess = TogaiNotificationListener.isEnabled(context),
                usageAccess = SystemIntelligenceService.hasUsageStatsPermission(context),
                screenContextInChat = SystemIntelligenceService.isScreenContextInChatEnabled(context),
                termuxInstalled = termux.isTermuxInstalled,
                termuxPermission = termux.hasRunCommandPermission,
                totalCommanderInstalled = tc.isInstalled(),
                pickedFolders = tc.trees()
            )
        }
    }
}

/**
 * The "Device integrations" destination: shows whether each permission the integrations need is
 * granted and opens the system screen (or permission dialog) that grants it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceIntegrationsScreen(screen: ScreenContext) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(DeviceIntegrationState.read(context)) }
    var message by remember { mutableStateOf<String?>(null) }
    fun refresh() { state = DeviceIntegrationState.read(context) }

    // Permissions are granted in other screens: re-read them whenever this one is shown again
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val termuxPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) message = "Termux permission denied. If Android no longer asks, grant it in Togai's app info > Permissions."
        refresh()
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { TotalCommanderService.getInstance(context).addTree(uri) }
                .onFailure { message = "Could not keep access to the folder: ${it.message}" }
        }
        refresh()
    }

    fun open(intent: Intent) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            message = "This device has no settings screen for that (${intent.action})."
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Device integrations") },
                navigationIcon = {
                    IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            message?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { message = null }) { Text("Dismiss") }
            }

            PermissionCard(
                title = "Screen reading (accessibility)",
                description = "Lets Togai read the text of the app you are using and act on it (click, scroll, back).",
                granted = state.accessibilityEnabled,
                action = "Open accessibility settings"
            ) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Use screen context in chat", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (state.accessibilityEnabled) "The chat includes the text of the last screen you viewed in another app."
                            else "Needs screen reading (above).",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = state.screenContextInChat,
                        enabled = state.accessibilityEnabled || state.screenContextInChat,
                        onCheckedChange = {
                            SystemIntelligenceService.setScreenContextInChatEnabled(context, it)
                            refresh()
                        }
                    )
                }
            }

            PermissionCard(
                title = "Notification access",
                description = "Needed to see what is playing (Now Playing). Togai does not read or store your notifications.",
                granted = state.notificationAccess,
                action = "Open notification access"
            ) { open(TogaiNotificationListener.settingsIntent(context)) }

            PermissionCard(
                title = "Usage access",
                description = "Lets Togai rank the apps you are likely to open next from your app usage.",
                granted = state.usageAccess,
                action = "Open usage access"
            ) {
                open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${context.packageName}")))
            }

            PermissionCard(
                title = "Termux commands",
                description = when {
                    !state.termuxInstalled -> "Install Termux (F-Droid or GitHub) to run Linux commands."
                    else -> "Lets Togai run commands in Termux. Also add allow-external-apps=true to ~/.termux/termux.properties in Termux."
                },
                granted = state.termuxInstalled && state.termuxPermission,
                action = if (state.termuxInstalled) "Grant Termux permission" else null
            ) { termuxPermission.launch(TermuxIntegrationService.RUN_COMMAND_PERMISSION) }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Folders for file operations", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Togai can copy, zip and sync files in folders you pick here." +
                            if (state.totalCommanderInstalled) " Files open in Total Commander." else " Install Total Commander to open files in it.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    state.pickedFolders.forEach { uri ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(Uri.decode(uri.lastPathSegment ?: uri.toString()), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = {
                                TotalCommanderService.getInstance(context).removeTree(uri)
                                refresh()
                            }) { Text("Remove") }
                        }
                    }
                    OutlinedButton(onClick = { pickFolder.launch(null) }) { Text("Pick a folder") }
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(title: String, description: String, granted: Boolean, action: String?, onAction: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(
                    if (granted) "Granted" else "Not granted",
                    color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge
                )
            }
            Text(description, style = MaterialTheme.typography.bodySmall)
            if (action != null) OutlinedButton(onClick = onAction) { Text(if (granted) "Manage" else action) }
        }
    }
}
