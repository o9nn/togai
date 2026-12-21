package org.ninelym.togai.ui.privacy

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ninelym.layla.analytics.UsageReport
import org.ninelym.layla.performance.BatteryOptimization
import org.ninelym.layla.performance.BatteryStatus
import org.ninelym.layla.privacy.ExportFormat
import org.ninelym.layla.privacy.PrivacyDashboard
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import org.ninelym.togai.ui.layla

/**
 * The privacy destination: where data goes (model endpoints, external services), what is stored
 * and how, export / delete all, analytics choices, measured usage and battery state.
 */
@Composable
fun PrivacyScreen(screen: ScreenContext) {
    val context = LocalContext.current
    val layla = remember { context.layla }
    val privacy = layla.privacyService
    val analytics = layla.analyticsService
    val scope = rememberCoroutineScope()
    var dashboard by remember { mutableStateOf<PrivacyDashboard?>(null) }
    var usage by remember { mutableStateOf<UsageReport?>(null) }
    var battery by remember { mutableStateOf<BatteryStatus?>(null) }
    var batteryTips by remember { mutableStateOf<List<BatteryOptimization>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var refreshes by remember { mutableIntStateOf(0) }
    var localAnalytics by remember { mutableStateOf(analytics.localAnalyticsEnabled) }
    var cloudAnalytics by remember { mutableStateOf(analytics.cloudAnalyticsEnabled) }

    LaunchedEffect(refreshes) {
        dashboard = withContext(Dispatchers.IO) { privacy.getPrivacyDashboard() }
        usage = analytics.getUsageReport(periodMs = 7L * 24 * 60 * 60 * 1000)
        battery = layla.performanceService.readBatteryStatus()
        batteryTips = layla.performanceService.getBatteryOptimizations()
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            message = runCatching {
                val export = withContext(Dispatchers.IO) { privacy.exportData(ExportFormat.JSON) }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)!!.use { it.write(export.content.toByteArray()) }
                }
                "Exported ${export.entryCount} items"
            }.getOrElse { "Export failed: ${it.message}" }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete all data?") },
            text = { Text("Deletes your conversations, accounts and session, analytics, sync copies and other app files on this device. Data already synced to the cloud is not deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { privacy.deleteAllData() }
                        message = if (result.success) "Deleted ${result.deletedCount} items" else "Some data could not be deleted: ${result.failures}"
                        refreshes++
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }

    Scaffold(topBar = {
        ScreenTopBar("Privacy", screen) { IconButton(onClick = { refreshes++ }) { Icon(Icons.Filled.Refresh, contentDescription = "Refresh") } }
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            message?.let { Text(it) }
            val d = dashboard
            if (d == null) {
                Text("Measuring\u2026")
            } else {
                val status = d.status
                SectionCard("Where your data goes (score ${d.privacyScore}/100)") {
                    Text(if (status.localProcessingOnly) "Everything stays on this device or your local network." else "Data leaves this device:")
                    status.thirdPartyServices.forEach { Text("\u2022 ${it.name}: ${it.purpose}", style = MaterialTheme.typography.bodySmall) }
                    Text(if (status.dataEncryptionEnabled) "All stored data is encrypted by the app." else
                        "Not encrypted by the app (Android's device encryption still applies): ${status.unencryptedStores.joinToString()}")
                }
                SectionCard("Stored on this device") {
                    d.stores.forEach { s ->
                        Text("${s.name}: ${s.inventory.summary} (${s.inventory.bytes / 1024} KB${if (s.encryptedAtRest) ", encrypted" else ""})")
                        Text(s.purpose, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { exportLauncher.launch("togai-data.json") }) { Text("Export") }
                        Button(onClick = { confirmDelete = true }) { Text("Delete all") }
                    }
                }
            }
            SectionCard("Analytics") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Record usage on this device", Modifier.weight(1f))
                    Switch(checked = localAnalytics, onCheckedChange = { localAnalytics = it; analytics.setLocalAnalyticsEnabled(it); refreshes++ })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Share usage with Firebase Analytics", Modifier.weight(1f))
                    Switch(checked = cloudAnalytics, onCheckedChange = { on ->
                        analytics.setCloudAnalyticsEnabled(on)
                            .onSuccess { cloudAnalytics = on; refreshes++ }
                            .onFailure { message = it.message }
                    })
                }
                usage?.let { u ->
                    Text("Last 7 days: ${u.totalSessions} sessions" +
                        (u.avgSessionDuration?.let { ", average ${it / 60_000} min ${(it / 1000) % 60} s" } ?: ""))
                    if (u.topFeatures.isNotEmpty()) Text("Most used: " + u.topFeatures.entries.take(3).joinToString { "${it.key} (${it.value})" })
                }
            }
            SectionCard("Battery") {
                val b = battery
                if (b == null) ErrorText("Battery state unavailable") else {
                    Text("${b.levelPercent?.let { "$it%" } ?: "Level unknown"}, ${if (b.charging) "charging" else "on battery"}" +
                        if (b.powerSaveMode) ", battery saver on" else "")
                }
                batteryTips.forEach { Text("\u2022 ${it.description}: ${it.recommendation}", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
