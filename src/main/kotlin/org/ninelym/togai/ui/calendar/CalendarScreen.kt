package org.ninelym.togai.ui.calendar

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.ninelym.layla.calendar.CalendarEvent
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import org.ninelym.togai.ui.findActivity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val CALENDAR_PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

/** The Calendar destination: device calendar events, natural-language creation and free-time search. */
@Composable
fun CalendarScreen(screen: ScreenContext, viewModel: CalendarViewModel = viewModel(factory = CalendarViewModel.Factory)) {
    val state by viewModel.state.collectAsState()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.onPermissionsResult(it)
    }
    Scaffold(topBar = {
        ScreenTopBar("Calendar", screen) {
            IconButton(onClick = viewModel::refresh) { Icon(Icons.Filled.Refresh, contentDescription = "Reload events") }
        }
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (state.missingPermissions.isNotEmpty()) {
                PermissionCard(state.missingPermissions) { launcher.launch(CALENDAR_PERMISSIONS) }
            } else {
                CreateCard(state, viewModel)
                state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                ErrorText(state.error)
                EventsCard(state, viewModel)
                FindTimeCard(state, viewModel)
            }
        }
    }
    state.draft?.let { DraftDialog(it, state, viewModel) }
}

@Composable
private fun PermissionCard(missing: List<String>, request: () -> Unit) {
    val context = LocalContext.current
    val activity = context.findActivity()
    // After a permanent denial the system dialog no longer appears; offer the app settings instead
    var asked by rememberSaveable { mutableStateOf(false) }
    val permanentlyDenied = asked && activity != null && missing.none { activity.shouldShowRequestPermissionRationale(it) }
    SectionCard("Calendar access") {
        Text(
            "Togai reads your device calendar to list upcoming events and to find free time, and only " +
                "writes to it when you confirm an event. Calendar data stays on this device; only the text " +
                "you type to create an event is sent to your configured model."
        )
        Text("Missing: " + missing.joinToString { it.substringAfterLast('.') }, style = MaterialTheme.typography.bodySmall)
        if (permanentlyDenied) {
            Text("Access was denied. Allow \"Calendars\" in the app's settings.", color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }) { Text("Open app settings") }
        } else {
            Button(onClick = { asked = true; request() }) { Text("Allow calendar access") }
        }
    }
}

@Composable
private fun CreateCard(state: CalendarUiState, viewModel: CalendarViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    SectionCard("New event") {
        OutlinedTextField(
            value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Describe it, e.g. \"Lunch with Ana Friday 1pm at Rosa's\"") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { viewModel.parse(text) }, enabled = text.isNotBlank() && !state.parsing) { Text("Read with model") }
            OutlinedButton(onClick = { viewModel.newDraft(nextHour()) }) { Text("Enter manually") }
            if (state.parsing) CircularProgressIndicator(Modifier.padding(4.dp), strokeWidth = 2.dp)
        }
        Text("You'll see the event before anything is added to your calendar.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun nextHour(): Long = (System.currentTimeMillis() / 3_600_000L + 1) * 3_600_000L

@Composable
private fun EventsCard(state: CalendarUiState, viewModel: CalendarViewModel) {
    SectionCard("Upcoming") {
        when {
            state.loading -> CircularProgressIndicator()
            state.events.isEmpty() -> Text("No events in the next 30 days.")
            else -> state.events.forEachIndexed { i, event ->
                if (i > 0) HorizontalDivider()
                EventRow(event, state, viewModel)
            }
        }
    }
}

@Composable
private fun EventRow(event: CalendarEvent, state: CalendarUiState, viewModel: CalendarViewModel) {
    val calendar = state.calendars.firstOrNull { it.id == event.calendarId }
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable(enabled = calendar?.writable == true) { viewModel.edit(event) }.padding(vertical = 4.dp)) {
        Text(event.title.ifBlank { "(no title)" }, style = MaterialTheme.typography.titleSmall)
        Text(formatRange(event.startTime, event.endTime), style = MaterialTheme.typography.bodySmall)
        event.location?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(calendar?.name ?: "", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
            if (calendar?.writable == true) {
                TextButton(onClick = { viewModel.edit(event) }) { Text("Edit") }
                TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete event?") },
            text = { Text("\"${event.title}\" will be removed from ${calendar?.name ?: "the calendar"}. If it repeats, every occurrence is removed.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; viewModel.delete(event) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun FindTimeCard(state: CalendarUiState, viewModel: CalendarViewModel) {
    var duration by rememberSaveable { mutableStateOf("30") }
    var participants by rememberSaveable { mutableStateOf("") }
    var timeOfDay by rememberSaveable { mutableStateOf("any") }
    var avoidWeekends by rememberSaveable { mutableStateOf(true) }
    SectionCard("Find a time") {
        OutlinedTextField(duration, { duration = it }, label = { Text("Length (minutes)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            participants, { participants = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Participants (calendar e-mails, comma separated)") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("any", "morning", "afternoon", "evening").forEach { option ->
                FilterChip(selected = timeOfDay == option, onClick = { timeOfDay = option }, label = { Text(option) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(avoidWeekends, { avoidWeekends = it })
            Text("Skip weekends")
        }
        Button(
            enabled = !state.searching && duration.toIntOrNull()?.let { it > 0 } == true,
            onClick = {
                viewModel.findTime(FindTimeRequest(
                    durationMinutes = duration.toInt(),
                    participants = participants.split(','),
                    timeOfDay = timeOfDay,
                    avoidWeekends = avoidWeekends
                ))
            }
        ) { Text("Search the next 7 days") }
        if (state.searching) CircularProgressIndicator()
        state.suggestions?.let { s ->
            Text("Checked ${s.busyBlocksConsidered} busy blocks" +
                if (s.participantsChecked.isNotEmpty()) " including ${s.participantsChecked.joinToString()}" else "",
                style = MaterialTheme.typography.bodySmall)
            if (s.participantsWithoutCalendar.isNotEmpty()) {
                Text("No calendar on this device for ${s.participantsWithoutCalendar.joinToString()}: their availability was not checked.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (s.slots.isEmpty()) Text("No free slot matches.")
            s.slots.forEach { slot ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatRange(slot.startTime, slot.endTime), modifier = Modifier.weight(1f))
                    TextButton(onClick = { viewModel.useSlot(slot) }) { Text("Book") }
                }
            }
        }
    }
}

@Composable
private fun DraftDialog(draft: EventDraft, state: CalendarUiState, viewModel: CalendarViewModel) {
    AlertDialog(
        onDismissRequest = viewModel::cancelDraft,
        title = { Text(if (draft.eventId == null) "Add this event?" else "Edit event") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (draft.fromModel) Text("Read by the model from your text. Check it before adding.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(draft.title, { viewModel.updateDraft(draft.copy(title = it)) }, label = { Text("Title") })
                OutlinedTextField(draft.start, { viewModel.updateDraft(draft.copy(start = it)) }, label = { Text("Start (${EventDraft.FORMAT})") })
                OutlinedTextField(draft.durationMinutes, { viewModel.updateDraft(draft.copy(durationMinutes = it)) }, label = { Text("Duration (minutes)") })
                OutlinedTextField(draft.location, { viewModel.updateDraft(draft.copy(location = it)) }, label = { Text("Location") })
                OutlinedTextField(draft.reminderMinutes, { viewModel.updateDraft(draft.copy(reminderMinutes = it)) }, label = { Text("Reminder (minutes before)") })
                OutlinedTextField(draft.description, { viewModel.updateDraft(draft.copy(description = it)) }, label = { Text("Description") })
                val writable = state.calendars.filter { it.writable }
                if (writable.size > 1) {
                    Text("Calendar", style = MaterialTheme.typography.labelMedium)
                    writable.forEach { cal ->
                        FilterChip(selected = draft.calendarId == cal.id, onClick = { viewModel.updateDraft(draft.copy(calendarId = cal.id)) },
                            label = { Text("${cal.name} (${cal.accountName})") })
                    }
                }
                ErrorText(state.error)
            }
        },
        confirmButton = { TextButton(onClick = viewModel::confirmDraft) { Text(if (draft.eventId == null) "Add" else "Save") } },
        dismissButton = { TextButton(onClick = viewModel::cancelDraft) { Text("Cancel") } }
    )
}

private val TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
private val HOUR: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

private fun formatRange(start: Long, end: Long): String {
    val zone = ZoneId.systemDefault()
    val s = Instant.ofEpochMilli(start).atZone(zone)
    val e = Instant.ofEpochMilli(end).atZone(zone)
    return s.format(TIME) + " – " + if (s.toLocalDate() == e.toLocalDate()) e.format(HOUR) else e.format(TIME)
}
