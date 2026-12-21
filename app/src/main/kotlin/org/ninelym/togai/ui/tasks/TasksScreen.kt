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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import org.ninelym.layla.taskmgr.TaskExecutionStatus
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import java.text.DateFormat
import java.util.Date

/** The Tasks destination: create, list and cancel background tasks. */
@Composable
fun TasksScreen(screen: ScreenContext, viewModel: TasksViewModel = viewModel(factory = TasksViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    Scaffold(topBar = { ScreenTopBar("Background tasks", screen) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            NewTaskCard(state, viewModel)
            state.message?.let { Text(it) }
            ErrorText(state.error)
            SectionCard("Scheduled with WorkManager") {
                if (state.durable.isEmpty()) Text("None. Durable tasks run even when the app is closed.")
                state.durable.forEachIndexed { i, task ->
                    if (i > 0) HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(viewModel.label(task.type), style = MaterialTheme.typography.titleSmall)
                            Text(
                                task.status.name.lowercase() +
                                    (task.periodicIntervalMs?.let { ", every ${it / 60_000} min" } ?: "") +
                                    (task.nextRunAt?.let { ", next ${time(it)}" } ?: "") +
                                    if (task.runAttempts > 0) ", ${task.runAttempts} attempt(s)" else "",
                                style = MaterialTheme.typography.bodySmall
                            )
                            task.message?.let { Text(it.take(300), style = MaterialTheme.typography.bodySmall) }
                        }
                        if (task.status == TaskExecutionStatus.QUEUED || task.status == TaskExecutionStatus.RUNNING) {
                            TextButton(onClick = { viewModel.cancelDurable(task.id) }) { Text("Cancel") }
                        }
                    }
                }
            }
            SectionCard("This session") {
                if (state.inProcess.isEmpty()) Text("None.")
                state.inProcess.forEach { task ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(task.name, style = MaterialTheme.typography.titleSmall)
                            Text("${task.status.name.lowercase()}, due ${time(task.dueAt)}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (task.status == TaskExecutionStatus.QUEUED || task.status == TaskExecutionStatus.RUNNING) {
                            TextButton(onClick = { viewModel.cancelInProcess(task.id) }) { Text("Cancel") }
                        }
                    }
                }
                if (state.history.isNotEmpty()) {
                    Text("Finished runs", style = MaterialTheme.typography.labelLarge)
                    state.history.take(10).forEach { run ->
                        Text("${run.taskName}: ${run.status.name.lowercase()} in ${run.executionTime} ms — ${run.result.message.take(200)}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = viewModel::clearFinished) { Text("Clear finished") }
                }
            }
        }
    }
}

@Composable
private fun NewTaskCard(state: TasksUiState, viewModel: TasksViewModel) {
    var type by rememberSaveable { mutableStateOf(state.kinds.firstOrNull()?.type.orEmpty()) }
    var prompt by rememberSaveable { mutableStateOf("") }
    var durable by rememberSaveable { mutableStateOf(true) }
    var delay by rememberSaveable { mutableStateOf("0") }
    var repeat by rememberSaveable { mutableStateOf("") }
    var network by rememberSaveable { mutableStateOf(true) }
    var charging by rememberSaveable { mutableStateOf(false) }
    val kind = state.kinds.firstOrNull { it.type == type }
    SectionCard("New task") {
        state.kinds.forEach { k ->
            FilterChip(selected = k.type == type, onClick = { type = k.type }, label = { Text(k.label) })
        }
        kind?.let { Text(it.description, style = MaterialTheme.typography.bodySmall) }
        if (kind?.needsPrompt == true) {
            OutlinedTextField(prompt, { prompt = it }, label = { Text("Prompt") }, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = durable, onClick = { durable = true }, label = { Text("Durable") })
            FilterChip(selected = !durable, onClick = { durable = false }, label = { Text("This session only") })
        }
        OutlinedTextField(delay, { delay = it }, label = { Text("Start in (minutes)") }, modifier = Modifier.fillMaxWidth())
        if (durable) {
            OutlinedTextField(repeat, { repeat = it }, label = { Text("Repeat every (minutes, ≥ 15; blank = once)") }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(network, { network = it }); Text("Needs network") }
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(charging, { charging = it }); Text("Only while charging") }
        }
        Button(onClick = {
            viewModel.create(NewTask(
                type = type,
                prompt = prompt,
                mode = if (durable) TaskMode.DURABLE else TaskMode.IN_PROCESS,
                delayMinutes = delay.trim().toLongOrNull() ?: -1,
                repeatMinutes = if (durable) repeat.trim().takeIf { it.isNotEmpty() }?.let { it.toLongOrNull() ?: 0 } else null,
                requiresNetwork = durable && network,
                requiresCharging = durable && charging
            ))
        }, enabled = kind != null) { Text("Create") }
    }
}

private fun time(millis: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))
