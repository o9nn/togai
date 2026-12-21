package org.ninelym.togai.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import org.ninelym.layla.tasker.TriggerType
import org.ninelym.layla.tasker.WorkflowExecution
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import java.text.DateFormat
import java.util.Date

/** The Workflows destination: AI workflows, their schedules and run history. */
@Composable
fun WorkflowsScreen(screen: ScreenContext, viewModel: WorkflowsViewModel = viewModel(factory = WorkflowsViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    Scaffold(topBar = { ScreenTopBar("Workflows", screen) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            state.message?.let { Text(it) }
            ErrorText(state.error)
            SectionCard("Your workflows") {
                if (state.rows.isEmpty()) Text("No workflows yet. Add a ready-made one or write your own below.")
                state.rows.forEachIndexed { i, row ->
                    if (i > 0) HorizontalDivider()
                    WorkflowRowView(row, viewModel)
                }
            }
            SectionCard("Ready-made") {
                state.presets.forEach { preset ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(preset.name, style = MaterialTheme.typography.titleSmall)
                            Text(preset.description + " (${preset.schedule})", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { viewModel.addPreset(preset) }) { Text("Add") }
                    }
                }
            }
            NewWorkflowCard(viewModel)
        }
    }
}

@Composable
private fun WorkflowRowView(row: WorkflowRow, viewModel: WorkflowsViewModel) {
    val w = row.workflow
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(w.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    when (w.trigger?.type) {
                        TriggerType.SCHEDULED -> "Scheduled: ${w.trigger.schedule}"
                        TriggerType.EVENT_BASED -> "On event \"${w.trigger.event}\""
                        else -> "Manual"
                    } + " · ${w.steps.size} step(s)" + if (!w.persisted) " · not stored" else "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = w.enabled, onCheckedChange = { viewModel.setEnabled(w.id, it) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (row.running) CircularProgressIndicator(Modifier.padding(8.dp), strokeWidth = 2.dp)
            else TextButton(onClick = { viewModel.runNow(w.id) }) { Text("Run now") }
            TextButton(onClick = { viewModel.delete(w.id) }) { Text("Delete") }
        }
        row.runs.forEach { RunLine(it) }
    }
}

@Composable
private fun RunLine(run: WorkflowExecution) {
    val duration = run.endTime?.let { " in ${it - run.startTime} ms" } ?: ""
    val outcome = run.error ?: (run.result as? Map<*, *>)?.values?.filterIsInstance<String>()?.lastOrNull()?.take(200) ?: ""
    Text(
        "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(run.startTime))}: " +
            "${run.status.name.lowercase()}$duration" + if (outcome.isNotEmpty()) " — $outcome" else "",
        style = MaterialTheme.typography.bodySmall,
        color = if (run.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun NewWorkflowCard(viewModel: WorkflowsViewModel) {
    var name by rememberSaveable { mutableStateOf("") }
    var prompt by rememberSaveable { mutableStateOf("") }
    var notify by rememberSaveable { mutableStateOf(true) }
    var trigger by rememberSaveable { mutableStateOf(TriggerChoice.MANUAL) }
    var schedule by rememberSaveable { mutableStateOf("daily:09:00") }
    var event by rememberSaveable { mutableStateOf("") }
    SectionCard("New workflow") {
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(prompt, { prompt = it }, label = { Text("What should the model do?") }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(notify, { notify = it }); Text("Notify me with the answer") }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TriggerChoice.values().forEach { t ->
                FilterChip(selected = trigger == t, onClick = { trigger = t }, label = { Text(t.name.lowercase()) })
            }
        }
        when (trigger) {
            TriggerChoice.SCHEDULED -> {
                OutlinedTextField(schedule, { schedule = it }, label = { Text("Schedule") }, modifier = Modifier.fillMaxWidth())
                Text("every:<minutes ≥ 15>, daily:<HH:mm> or once:<epoch ms>", style = MaterialTheme.typography.bodySmall)
            }
            TriggerChoice.EVENT -> OutlinedTextField(event, { event = it }, label = { Text("Event name") }, modifier = Modifier.fillMaxWidth())
            TriggerChoice.MANUAL -> Unit
        }
        Button(onClick = {
            viewModel.create(NewWorkflow(name = name, prompt = prompt, notify = notify, trigger = trigger, schedule = schedule, event = event))
        }) { Text("Create") }
    }
}
