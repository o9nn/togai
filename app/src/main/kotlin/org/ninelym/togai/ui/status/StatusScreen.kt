package org.ninelym.togai.ui.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material3.TextButton
import org.ninelym.layla.notification.rememberNotificationPermissionRequest
import org.ninelym.togai.ui.ScreenContext
import java.text.DateFormat
import java.util.Date

/** The status destination: measured state of the model endpoints, native libraries and memory. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatusScreen(screen: ScreenContext, viewModel: StatusViewModel = viewModel(factory = StatusViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Status") },
                navigationIcon = {
                    IconButton(onClick = screen.openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Open navigation") }
                },
                actions = {
                    IconButton(onClick = { viewModel.refresh() }) { Icon(Icons.Filled.Refresh, contentDescription = "Measure again") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Section("Model endpoints") {
                state.endpoints.forEachIndexed { index, endpoint ->
                    if (index > 0) HorizontalDivider()
                    EndpointRow(endpoint)
                }
            }
            AppSection(viewModel)
            Section("Native libraries") {
                Text("Loaded (${state.libraries.loaded.size}): " + state.libraries.loaded.joinToString().ifEmpty { "none" })
                if (state.libraries.failed.isNotEmpty()) {
                    Text("Not available (${state.libraries.failed.size}):", color = MaterialTheme.colorScheme.error)
                    state.libraries.failed.forEach { (name, reason) ->
                        Text("\u2022 $name: $reason", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            viewModel.memory?.let { flow ->
                val memory by flow.collectAsState()
                Section("Memory") {
                    Text("Available ${memory.availableMemoryMB} MB of ${memory.totalMemoryMB} MB (${memory.usagePercentage.toInt()}% used)")
                    Text("Native heap ${memory.nativeHeapMB} MB, Java heap ${memory.dalvikHeapMB} MB")
                    if (memory.isLowMemory) Text("The system reports low memory.", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun AppSection(viewModel: StatusViewModel) {
    val app by viewModel.app.collectAsState()
    val requestNotifications = rememberNotificationPermissionRequest { viewModel.refreshNotifications() }
    Section("App") {
        when (app.notificationsAllowed) {
            true -> Text("Notifications: allowed")
            false -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Notifications: not allowed", color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = requestNotifications) { Text("Allow") }
            }
            null -> Unit
        }
        app.memories?.let { Text("Saved memories: $it") }
        app.memoriesError?.let { Text("Memories unavailable: $it", color = MaterialTheme.colorScheme.error) }
        app.syncState?.let { sync ->
            Text("Cloud sync: ${sync.name.lowercase().replace('_', ' ')}" +
                (app.lastSyncTime?.let { ", last ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it))}" } ?: ""))
        }
        app.billingState?.let { Text("Google Play Billing: ${it.name.lowercase()}") }
        if (app.engineAtoms != null) {
            val engine = app.engine
            Text("Cognitive engine: ${app.engineAtoms} atoms, ${app.engineLinks} links" +
                (engine?.let { ", ${it.cyclesRun} attention cycles this session" } ?: ""))
            engine?.persistenceError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            engine?.meshUrls?.takeIf { it.isNotEmpty() }?.let { Text("Mesh API at ${it.joinToString()}", style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun EndpointRow(endpoint: EndpointStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(endpoint.role, style = MaterialTheme.typography.titleSmall)
        val config = endpoint.config
        if (config == null) {
            Text("Not configured: ${endpoint.configError}", color = MaterialTheme.colorScheme.error)
            return
        }
        Text("${config.model} at ${config.baseUrl}" + if (endpoint.sameAsChat) " (the chat endpoint)" else "")
        Text(if (config.apiKey != null) "API key set" else "No API key", style = MaterialTheme.typography.bodySmall)
        val probe = endpoint.probe
        if (probe == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("Measuring\u2026")
            }
            return
        }
        val (label, color) = when {
            !probe.reachable -> "Unreachable" to MaterialTheme.colorScheme.error
            probe.modelListed == false -> "Reachable, model not served" to MaterialTheme.colorScheme.error
            else -> "Reachable" to Color.Unspecified
        }
        Text("$label (${probe.elapsedMs} ms)", color = color)
        probe.servedModels?.let { Text("Server lists: ${it.joinToString().ifEmpty { "no models" }}", style = MaterialTheme.typography.bodySmall) }
        if (!probe.reachable) probe.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
