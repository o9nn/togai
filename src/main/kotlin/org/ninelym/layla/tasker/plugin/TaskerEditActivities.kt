package org.ninelym.layla.tasker.plugin

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.ninelym.layla.tasker.TaskerActionInfo
import org.ninelym.layla.tasker.TaskerEventInfo
import org.ninelym.layla.tasker.TaskerPluginService

/** The app's Tasker plugin service, or a standalone one (its action and event lists are the same). */
private fun ComponentActivity.taskerService(): TaskerPluginService =
    TaskerPluginService.workerServiceProvider(applicationContext) ?: TaskerPluginService(context = applicationContext)

/**
 * Tasker's EDIT_SETTING screen: pick a Layla action and fill in its parameters (Tasker %variables
 * are allowed). Returns the Locale bundle and blurb to Tasker.
 */
class TaskerActionEditActivity : ComponentActivity() {

    /** Shows [TaskerActionEditor], pre-filled from the bundle Tasker passes when editing. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val actions = taskerService().getAvailableActions()
        val existing = TaskerPluginContract.readAction(runCatching { intent.getBundleExtra(TaskerPluginContract.EXTRA_BUNDLE) }.getOrNull())
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    TaskerActionEditor(
                        actions = actions,
                        initial = existing,
                        onSave = { config ->
                            val name = actions.firstOrNull { it.id == config.actionId }?.name ?: config.actionId
                            setResult(Activity.RESULT_OK, TaskerPluginContract.actionEditResult(config, name))
                            finish()
                        },
                        onCancel = { setResult(Activity.RESULT_CANCELED); finish() }
                    )
                }
            }
        }
    }
}

/**
 * Tasker's EDIT_CONDITION screen for Layla events: pick which event the profile reacts to.
 */
class TaskerEventEditActivity : ComponentActivity() {

    /** Shows [TaskerEventEditor]. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val events = taskerService().getAvailableEvents()
        val existing = TaskerPluginContract.readEventId(runCatching { intent.getBundleExtra(TaskerPluginContract.EXTRA_BUNDLE) }.getOrNull())
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    TaskerEventEditor(
                        events = events,
                        initialEventId = existing,
                        onSave = { event ->
                            val variables = EVENT_VARIABLES[event.id].orEmpty()
                            setResult(Activity.RESULT_OK, TaskerPluginContract.eventEditResult(event.id, event.name, variables))
                            finish()
                        },
                        onCancel = { setResult(Activity.RESULT_CANCELED); finish() }
                    )
                }
            }
        }
    }

    private companion object {
        /** Data keys each built-in event carries (become %layla_<key>). */
        val EVENT_VARIABLES = mapOf(
            TaskerPluginService.EVENT_TASK_COMPLETE to listOf("taskId", "result")
        )
    }
}

/**
 * Action picker with one text field per parameter of the selected action.
 */
@Composable
fun TaskerActionEditor(
    actions: List<TaskerActionInfo>,
    initial: TaskerPluginContract.ActionConfig?,
    onSave: (TaskerPluginContract.ActionConfig) -> Unit,
    onCancel: () -> Unit
) {
    var selectedId by remember { mutableStateOf(initial?.actionId?.takeIf { id -> actions.any { it.id == id } } ?: actions.firstOrNull()?.id) }
    val values = remember { mutableStateMapOf<String, String>().apply { initial?.parameters?.let { putAll(it) } } }
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Layla action", style = MaterialTheme.typography.titleLarge)
        actions.forEach { action ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = action.id == selectedId, onClick = { selectedId = action.id }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = action.id == selectedId, onClick = { selectedId = action.id })
                Column {
                    Text(action.name, style = MaterialTheme.typography.bodyLarge)
                    Text(action.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val selected = actions.firstOrNull { it.id == selectedId }
        selected?.parameters?.forEach { parameter ->
            OutlinedTextField(
                value = values[parameter].orEmpty(),
                onValueChange = { values[parameter] = it },
                label = { Text(parameter) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Text("Tasker variables such as %CLIP may be used; the result is stored in %layla_result.",
            style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Button(
                enabled = selected != null,
                onClick = {
                    selected?.let { action ->
                        onSave(TaskerPluginContract.ActionConfig(action.id, action.parameters.associateWith { values[it].orEmpty() }))
                    }
                }
            ) { Text("Save") }
        }
    }
}

/**
 * Event picker.
 */
@Composable
fun TaskerEventEditor(
    events: List<TaskerEventInfo>,
    initialEventId: String?,
    onSave: (TaskerEventInfo) -> Unit,
    onCancel: () -> Unit
) {
    var selectedId by remember { mutableStateOf(initialEventId ?: events.firstOrNull()?.id) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Layla event", style = MaterialTheme.typography.titleLarge)
        events.forEach { event ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = event.id == selectedId, onClick = { selectedId = event.id }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = event.id == selectedId, onClick = { selectedId = event.id })
                Column {
                    Text(event.name, style = MaterialTheme.typography.bodyLarge)
                    Text(event.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Button(enabled = selectedId != null, onClick = { events.firstOrNull { it.id == selectedId }?.let(onSave) }) { Text("Save") }
        }
    }
}
