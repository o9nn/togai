package org.ninelym.togai.ui.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.calendar.CalendarEvent
import org.ninelym.layla.calendar.CalendarInfo
import org.ninelym.layla.calendar.CalendarPermissionException
import org.ninelym.layla.calendar.CalendarService
import org.ninelym.layla.calendar.MeetingPreferences
import org.ninelym.layla.calendar.MeetingSuggestions
import org.ninelym.layla.calendar.TimeSlot
import org.ninelym.togai.TogaiApplication
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * An event being reviewed or edited before it is written to the calendar. Times are text in
 * [EventDraft.FORMAT] so the user can correct what the model parsed.
 */
data class EventDraft(
    /** Provider id of the event being edited, or null for a new event. */
    val eventId: String? = null,
    /** Calendar the event goes to. */
    val calendarId: String,
    /** Title. */
    val title: String,
    /** Description. */
    val description: String = "",
    /** Start, local time in [FORMAT]. */
    val start: String,
    /** Duration in minutes, as text. */
    val durationMinutes: String,
    /** Location. */
    val location: String = "",
    /** Reminder minutes before the start, as text; blank for none. */
    val reminderMinutes: String = "",
    /** True when the model produced this draft from the user's text. */
    val fromModel: Boolean = false
) {
    /** The event, or a failure naming the field that is wrong. */
    fun toEvent(zone: ZoneId): Result<CalendarEvent> = runCatching {
        require(title.isNotBlank()) { "The event needs a title" }
        val startTime = runCatching { LocalDateTime.parse(start.trim(), FORMATTER) }
            .getOrElse { throw IllegalArgumentException("Start must look like 2026-12-24 18:30") }
            .atZone(zone).toInstant().toEpochMilli()
        val minutes = durationMinutes.trim().toLongOrNull()?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Duration must be a positive number of minutes")
        val reminder = reminderMinutes.trim().takeIf { it.isNotEmpty() }?.let {
            it.toIntOrNull()?.takeIf { m -> m >= 0 } ?: throw IllegalArgumentException("Reminder must be a number of minutes")
        }
        CalendarEvent(
            id = eventId.orEmpty(),
            calendarId = calendarId,
            title = title.trim(),
            description = description.trim().ifEmpty { null },
            startTime = startTime,
            endTime = startTime + minutes * 60_000L,
            location = location.trim().ifEmpty { null },
            reminder = reminder
        )
    }

    /** Format and conversion. */
    companion object {
        /** Format of [start]. */
        const val FORMAT = "yyyy-MM-dd HH:mm"
        private val FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern(FORMAT)

        /** [millis] as local time in [FORMAT]. */
        fun formatTime(millis: Long, zone: ZoneId): String =
            LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone).format(FORMATTER)

        /** A draft for editing [event]. */
        fun of(event: CalendarEvent, zone: ZoneId, fromModel: Boolean = false) = EventDraft(
            eventId = event.id.ifEmpty { null },
            calendarId = event.calendarId,
            title = event.title,
            description = event.description.orEmpty(),
            start = formatTime(event.startTime, zone),
            durationMinutes = ((event.endTime - event.startTime) / 60_000L).toString(),
            location = event.location.orEmpty(),
            reminderMinutes = event.reminder?.toString().orEmpty(),
            fromModel = fromModel
        )
    }
}

/** The "find a time" request. */
data class FindTimeRequest(
    /** Meeting length in minutes. */
    val durationMinutes: Int = 30,
    /** Other participants' calendar accounts (e-mail addresses). */
    val participants: List<String> = emptyList(),
    /** morning, afternoon, evening or any. */
    val timeOfDay: String = "any",
    /** Skip Saturdays and Sundays. */
    val avoidWeekends: Boolean = true,
    /** Minutes kept free around other events. */
    val breakMinutes: Int = 10,
    /** Days to search. */
    val days: Int = 7
)

/** What the Calendar screen shows. */
data class CalendarUiState(
    /** Calendar permissions the user still has to grant; empty when access is granted. */
    val missingPermissions: List<String> = emptyList(),
    /** True while events are being read. */
    val loading: Boolean = true,
    /** Upcoming events, soonest first. */
    val events: List<CalendarEvent> = emptyList(),
    /** Calendars on the device. */
    val calendars: List<CalendarInfo> = emptyList(),
    /** Calendar new events go to by default. */
    val defaultCalendarId: String? = null,
    /** True while the model parses the user's text. */
    val parsing: Boolean = false,
    /** An event waiting for the user's confirmation (new or edited). */
    val draft: EventDraft? = null,
    /** True while free times are searched. */
    val searching: Boolean = false,
    /** Result of the last "find a time". */
    val suggestions: MeetingSuggestions? = null,
    /** A short confirmation of the last change. */
    val message: String? = null,
    /** The last failure. */
    val error: String? = null
)

/**
 * Backs the Calendar screen: upcoming events from the device calendar ([CalendarService]),
 * natural-language event creation with review before insert, edit/delete, and free-time search.
 * Calendar permission problems are turned into [CalendarUiState.missingPermissions] so the screen
 * can ask for them.
 */
class CalendarViewModel(
    private val service: CalendarService,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** Days of upcoming events listed. */
    private val horizonDays: Int = 30
) : ViewModel() {

    private val _state = MutableStateFlow(CalendarUiState())

    /** Current screen state. */
    val state: StateFlow<CalendarUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    /** Read calendars and upcoming events again (e.g. after the user granted access). */
    fun refresh() {
        _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            val result = runCatching {
                service.initialize().getOrThrow()
                val calendars = service.getCalendars().getOrThrow()
                val events = service.getUpcomingEvents(count = 100, horizonDays = horizonDays).getOrThrow()
                Triple(calendars, events, service.getDefaultCalendarId())
            }
            result.onSuccess { (calendars, events, defaultId) ->
                _state.update {
                    it.copy(loading = false, missingPermissions = emptyList(), calendars = calendars, events = events, defaultCalendarId = defaultId)
                }
            }.onFailure(::fail)
        }
    }

    /** The permission dialog closed; [granted] maps each permission to whether it was granted. */
    fun onPermissionsResult(granted: Map<String, Boolean>) {
        if (granted.values.all { it }) refresh()
        else _state.update { it.copy(missingPermissions = granted.filterValues { g -> !g }.keys.toList(), loading = false) }
    }

    /** Let the model turn [text] into an event draft for the user to check. */
    fun parse(text: String) {
        if (text.isBlank()) return
        _state.update { it.copy(parsing = true, error = null, message = null) }
        viewModelScope.launch {
            service.parseEvent(text)
                .onSuccess { event -> _state.update { it.copy(parsing = false, draft = EventDraft.of(event, zone, fromModel = true)) } }
                .onFailure { e -> _state.update { it.copy(parsing = false) }; fail(e) }
        }
    }

    /** Start a new, empty event at [startMillis] (e.g. a suggested free slot). */
    fun newDraft(startMillis: Long, durationMinutes: Long = 30, title: String = "") {
        val calendarId = _state.value.defaultCalendarId ?: _state.value.calendars.firstOrNull { it.writable }?.id
        if (calendarId == null) {
            _state.update { it.copy(error = "No writable calendar on this device") }
            return
        }
        _state.update {
            it.copy(draft = EventDraft(calendarId = calendarId, title = title, start = EventDraft.formatTime(startMillis, zone),
                durationMinutes = durationMinutes.toString()))
        }
    }

    /** Edit [event]. */
    fun edit(event: CalendarEvent) = _state.update { it.copy(draft = EventDraft.of(event, zone)) }

    /** Replace the draft being edited. */
    fun updateDraft(draft: EventDraft) = _state.update { it.copy(draft = draft) }

    /** Discard the draft. */
    fun cancelDraft() = _state.update { it.copy(draft = null) }

    /** Write the draft to the calendar (insert or update). */
    fun confirmDraft() {
        val draft = _state.value.draft ?: return
        val event = draft.toEvent(zone).getOrElse { e -> _state.update { it.copy(error = e.message) }; return }
        viewModelScope.launch {
            val result = if (draft.eventId == null) service.createEvent(event).map { "Added \"${event.title}\"" }
            else service.updateEvent(draft.eventId, event).map { "Updated \"${event.title}\"" }
            result.onSuccess { msg -> _state.update { it.copy(draft = null, message = msg, error = null) }; refresh() }
                .onFailure(::fail)
        }
    }

    /** Delete [event] from the calendar. */
    fun delete(event: CalendarEvent) {
        viewModelScope.launch {
            service.deleteEvent(event.id)
                .onSuccess { _state.update { it.copy(message = "Deleted \"${event.title}\"", draft = null) }; refresh() }
                .onFailure(::fail)
        }
    }

    /** Search free slots for [request] in the user's (and visible participants') calendars. */
    fun findTime(request: FindTimeRequest) {
        _state.update { it.copy(searching = true, error = null, suggestions = null) }
        viewModelScope.launch {
            service.suggestMeetingTimes(
                duration = request.durationMinutes * 60_000L,
                participants = request.participants.map { it.trim() }.filter { it.isNotEmpty() },
                preferences = MeetingPreferences(
                    preferredTimeOfDay = request.timeOfDay,
                    avoidDays = if (request.avoidWeekends) listOf("weekends") else emptyList(),
                    minBreakBetweenMeetings = request.breakMinutes
                ),
                searchDays = request.days
            ).onSuccess { s -> _state.update { it.copy(searching = false, suggestions = s) } }
                .onFailure { e -> _state.update { it.copy(searching = false) }; fail(e) }
        }
    }

    /** Create a draft for a suggested [slot]. */
    fun useSlot(slot: TimeSlot) = newDraft(slot.startTime, (slot.endTime - slot.startTime) / 60_000L)

    /** Hide the message and error. */
    fun dismissMessages() = _state.update { it.copy(message = null, error = null) }

    private fun fail(e: Throwable) {
        if (e is CalendarPermissionException) {
            _state.update { it.copy(loading = false, missingPermissions = e.permissions) }
        } else {
            _state.update { it.copy(loading = false, error = e.message ?: e.toString()) }
        }
    }

    /** Factory. */
    companion object {
        /** Creates the ViewModel with the app's calendar service. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { CalendarViewModel((this[APPLICATION_KEY] as TogaiApplication).layla.calendarService) }
        }
    }
}
