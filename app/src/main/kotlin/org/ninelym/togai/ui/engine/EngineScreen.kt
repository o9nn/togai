package org.ninelym.togai.ui.engine

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.layla.cognition.AtomView
import org.ninelym.layla.cognition.CognitionService
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** The Engine destination: the app's cognitive engine, its hypergraph and the Mesh API server. */
@Composable
fun EngineScreen(screen: ScreenContext, viewModel: EngineViewModel = viewModel(factory = EngineViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    Scaffold(topBar = {
        ScreenTopBar("Cognitive engine", screen) {
            IconButton(onClick = viewModel::refresh) { Icon(Icons.Filled.Refresh, contentDescription = "Measure again") }
        }
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ErrorText(state.error)
            StatisticsCard(state, viewModel)
            BrowserCard(state, viewModel)
            IntrospectionCard(state, viewModel)
            MeshCard(state, viewModel)
        }
    }
    state.selected?.let { AtomDialog(it, state, viewModel) }
}

private fun f(value: Float) = String.format(Locale.ROOT, "%.2f", value)
private fun time(millis: Long?) = millis?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(it)) } ?: "never"

@Composable
private fun StatisticsCard(state: EngineUiState, viewModel: EngineViewModel) {
    val s = state.status
    SectionCard("Statistics") {
        val stats = state.statistics
        if (stats == null) Text("Measuring…") else {
            Text("${stats.atoms} atoms, ${stats.links} links, mean STI ${f(stats.averageSti)}, health ${stats.healthPercentage.toInt()}%")
            if (stats.typeDistribution.isNotEmpty()) {
                Text(stats.typeDistribution.entries.joinToString { "${it.key.name.lowercase()} ${it.value}" }, style = MaterialTheme.typography.bodySmall)
            }
            Text("Attention (STI) distribution", style = MaterialTheme.typography.labelLarge)
            val max = stats.stiHistogram.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
            stats.stiHistogram.forEach { (bucket, count) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(bucket.label, Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
                    Box(Modifier.weight(1f).height(12.dp)) {
                        Box(Modifier.fillMaxWidth(count.toFloat() / max).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
                    }
                    Text(" $count", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("Highest STI", style = MaterialTheme.typography.labelLarge)
            if (stats.topAtoms.isEmpty()) Text("No atoms yet: chat or save a memory and they appear here.")
            stats.topAtoms.forEach { AtomLine(it) { viewModel.select(it) } }
        }
        HorizontalDivider()
        Text(
            "Attention cycles this session: ${s.cyclesRun} (last ${time(s.lastCycleAt)}, ${s.lastCycleFocus} atoms in focus)\n" +
                "Last fed by chat/memories: ${time(s.lastIngestAt)}\nSaved: ${time(s.savedAt)}; restored: ${time(s.restoredAt)}",
            style = MaterialTheme.typography.bodySmall
        )
        ErrorText(s.persistenceError)
        ErrorText(s.ingestError)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = viewModel::runAttentionCycle) { Text("Run attention cycle") }
            OutlinedButton(onClick = viewModel::save) { Text("Save now") }
        }
    }
}

@Composable
private fun AtomLine(atom: AtomView, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 2.dp)) {
        Text(atom.name.take(100), style = MaterialTheme.typography.bodyMedium)
        Text("${atom.type.name.lowercase()} · STI ${f(atom.sti)} · LTI ${f(atom.lti)}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BrowserCard(state: EngineUiState, viewModel: EngineViewModel) {
    SectionCard("Hypergraph") {
        OutlinedTextField(state.query, viewModel::search, label = { Text("Search atoms") }, modifier = Modifier.fillMaxWidth())
        if (state.results.isEmpty()) Text("No matching atoms.")
        state.results.take(30).forEach { AtomLine(it) { viewModel.select(it) } }
    }
}

@Composable
private fun AtomDialog(atom: AtomView, state: EngineUiState, viewModel: EngineViewModel) {
    AlertDialog(
        onDismissRequest = viewModel::clearSelection,
        title = { Text(atom.type.name.lowercase()) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(atom.name)
                Text("id ${atom.id}\nSTI ${f(atom.sti)}, LTI ${f(atom.lti)}, truth ${f(atom.strength)} (confidence ${f(atom.confidence)})",
                    style = MaterialTheme.typography.bodySmall)
                Text("Links (${state.selectedLinks.size})", style = MaterialTheme.typography.labelLarge)
                state.selectedLinks.forEach { link ->
                    link.others.forEach { other ->
                        Text(
                            (if (link.outgoing) "→ ${link.label} → " else "← ${link.label} ← ") + other.name.take(80),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.clickable { viewModel.select(other) }
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = viewModel::clearSelection) { Text("Close") } }
    )
}

@Composable
private fun IntrospectionCard(state: EngineUiState, viewModel: EngineViewModel) {
    SectionCard("Self-observation") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = viewModel::introspect) { Text("Introspect") }
            OutlinedButton(onClick = viewModel::measurePhase6) { Text("Measure Phase 6") }
        }
        state.introspection?.let { r ->
            Text("Complexity ${f(r.hypergraphComplexity)}, attention coherence ${f(r.attentionCoherence)}, " +
                "processing efficiency ${f(r.processingEfficiency)}, ${r.ruleCount} rules, ${r.metaAtoms.size} meta-atoms")
            r.insights.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
        }
        state.phase6?.let { p ->
            Text("Phase 6 tensor: functions ${f(p.functions)}, tests ${f(p.tests)}, docs ${f(p.docs)}, " +
                "synthesis ${f(p.synthesis)}, autonomy ${f(p.autonomy)}")
        }
    }
}

@Composable
private fun MeshCard(state: EngineUiState, viewModel: EngineViewModel) {
    val running = state.status.meshUrls.isNotEmpty()
    var port by rememberSaveable { mutableStateOf(CognitionService.DEFAULT_MESH_PORT.toString()) }
    var lan by rememberSaveable { mutableStateOf(false) }
    var confirmLan by rememberSaveable { mutableStateOf(false) }
    SectionCard("Cognitive Mesh API") {
        Text("Serves the engine over HTTP and WebSocket for agents (Unity, ROS, web) to register, send sensor data and request actions.",
            style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (running) "Running" else "Stopped", Modifier.weight(1f))
            Switch(checked = running, onCheckedChange = { on ->
                if (!on) viewModel.stopMesh()
                else if (lan) confirmLan = true
                else viewModel.startMesh(port.toIntOrNull() ?: CognitionService.DEFAULT_MESH_PORT, lan = false)
            })
        }
        state.status.meshUrls.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
        if (running && state.status.meshLan) {
            Text("Reachable from your network without authentication.", color = MaterialTheme.colorScheme.error)
        }
        if (!running) {
            OutlinedTextField(port, { port = it }, label = { Text("Port") }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(lan, { lan = it })
                Text("Allow other devices on the network")
            }
        }
        ErrorText(state.status.meshError)
    }
    if (confirmLan) {
        AlertDialog(
            onDismissRequest = { confirmLan = false },
            title = { Text("Open to the network?") },
            text = {
                Text("The Mesh API has no authentication. Anyone on the same network can read your engine's atoms " +
                    "(which include text from your chats and memories) and add to it while it runs.")
            },
            confirmButton = {
                Button(onClick = {
                    confirmLan = false
                    viewModel.startMesh(port.toIntOrNull() ?: CognitionService.DEFAULT_MESH_PORT, lan = true)
                }) { Text("Start on network") }
            },
            dismissButton = { TextButton(onClick = { confirmLan = false }) { Text("Cancel") } }
        )
    }
}
