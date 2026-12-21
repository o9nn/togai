package org.ninelym.layla.calendar

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.askJson
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Thrown when the user has not granted the calendar runtime permission the operation needs.
 * The UI should request [permissions] (for example with `ActivityResultContracts.RequestMultiplePermissions`)
 * and retry.
 */
class CalendarPermissionException(
    /** The permissions that are missing. */
    val permissions: List<String>
) : SecurityException(
    "Calendar access needs the ${permissions.joinToString { it.substringAfterLast('.') }} permission; " +
        "ask the user to grant it and try again"
)

/**
 * Calendar service backed by the device calendar (`CalendarContract`).
 *
 * Calendars are the ones synced to the device (Google, Exchange, local, ...); events, reminders and
 * busy times are read and written through the [ContentResolver]. Natural-language event creation and
 * meeting preparation use the configured language model ([LanguageModels]); everything else is plain
 * calendar data. Every operation fails with [CalendarPermissionException] while READ_CALENDAR /
 * WRITE_CALENDAR are not granted, and with [IllegalStateException] when the service was created
 * without an Android [Context].
 */
class CalendarService(
    /** Android context used for the calendar provider and permission checks; null disables the calendar. */
    private val context: Context? = null,
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    @Volatile
    private var defaultCalendarId: String? = null

    /**
     * Load the device calendars and choose a default writable calendar (the primary one when the
     * provider marks one). Fails without a context, without permission, or when no calendar exists.
     */
    suspend fun initialize(): Result<Unit> = runCatching {
        val calendars = queryCalendars()
        if (defaultCalendarId == null || calendars.none { it.id == defaultCalendarId }) {
            defaultCalendarId = (calendars.firstOrNull { it.writable && it.isPrimary }
                ?: calendars.firstOrNull { it.writable })?.id
        }
    }

    /**
     * All calendars visible on the device (requires READ_CALENDAR).
     */
    suspend fun getCalendars(): Result<List<CalendarInfo>> = runCatching { queryCalendars() }

    /**
     * Use [calendarId] for events created without an explicit calendar. The calendar must exist and
     * accept new events.
     */
    suspend fun setDefaultCalendar(calendarId: String): Result<Unit> = runCatching {
        val calendar = queryCalendars().firstOrNull { it.id == calendarId }
            ?: throw NoSuchElementException("Calendar not found: $calendarId")
        require(calendar.writable) { "Calendar '${calendar.name}' is read-only" }
        defaultCalendarId = calendarId
    }

    /** The calendar new events go to, or null when no writable calendar has been chosen. */
    fun getDefaultCalendarId(): String? = defaultCalendarId

    /**
     * Parse [description] with the language model ("lunch with Ana Friday 1pm at Rosa's") and insert
     * the resulting event into the default calendar. To let the user check the event first, use
     * [parseEvent] and then [createEvent].
     */
    suspend fun createEventFromNaturalLanguage(description: String): Result<CalendarEvent> = runCatching {
        requireWrite()
        val event = parseEvent(description).getOrThrow()
        val id = insertEvent(event)
        event.copy(id = id)
    }

    /**
     * Parse [description] with the language model into an event for the default calendar WITHOUT
     * inserting it (its [CalendarEvent.id] is blank), so the user can review and edit it before
     * [createEvent]. Fails without calendar write permission, without a writable calendar, or when
     * the model is missing or returns no title/start time.
     */
    suspend fun parseEvent(description: String): Result<CalendarEvent> = runCatching {
        requireWrite()
        val calendarId = defaultCalendarId ?: run { initialize().getOrThrow(); defaultCalendarId }
            ?: throw IllegalStateException("No writable calendar on this device to add the event to")
        val details = parseEventDetails(description)
        CalendarEvent(
            id = "",
            calendarId = calendarId,
            title = details.title,
            description = details.description,
            startTime = details.startTime,
            endTime = details.endTime,
            location = details.location,
            reminder = details.reminder
        )
    }

    /**
     * Event occurrences overlapping [startTime, endTime) (epoch millis), recurring events expanded,
     * from all calendars or only [calendarId]. Read from `CalendarContract.Instances`.
     */
    suspend fun getEvents(
        startTime: Long,
        endTime: Long,
        calendarId: String? = null
    ): Result<List<CalendarEvent>> = runCatching {
        queryInstances(startTime, endTime, calendarId?.let { listOf(it) }, includeFree = true)
            .map { it.event }
    }

    /** The event with provider id [eventId], or null when there is none. */
    suspend fun getEvent(eventId: String): Result<CalendarEvent?> = runCatching { queryEvent(eventId) }

    /**
     * The next [count] event occurrences starting after now, looking [horizonDays] ahead.
     */
    suspend fun getUpcomingEvents(count: Int = 10, horizonDays: Int = 30): Result<List<CalendarEvent>> = runCatching {
        val now = clock()
        queryInstances(now, now + horizonDays * DAY_MS, null, includeFree = true)
            .map { it.event }
            .filter { it.startTime > now }
            .take(count)
    }

    /**
     * Insert [event] into its calendar (or the default calendar when [CalendarEvent.calendarId] is
     * blank). Returns the provider's event id.
     */
    suspend fun createEvent(event: CalendarEvent): Result<String> = runCatching {
        requireWrite()
        val calendarId = event.calendarId.ifBlank { defaultCalendarId ?: "" }
        require(calendarId.isNotBlank()) { "No calendar given and no default calendar chosen" }
        insertEvent(event.copy(calendarId = calendarId))
    }

    /**
     * Replace the title, description, times, location, calendar and reminder of event [eventId].
     */
    suspend fun updateEvent(eventId: String, event: CalendarEvent): Result<Unit> = runCatching {
        requireWrite()
        val id = eventId.toLongOrNull() ?: throw IllegalArgumentException("Not a calendar event id: $eventId")
        withContext(Dispatchers.IO) {
            val values = eventValues(event).apply {
                if (event.calendarId.isBlank()) remove(CalendarContract.Events.CALENDAR_ID)
            }
            val rows = resolver().update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), values, null, null)
            if (rows == 0) throw NoSuchElementException("Event not found: $eventId")
            resolver().delete(
                CalendarContract.Reminders.CONTENT_URI,
                "${CalendarContract.Reminders.EVENT_ID} = ?", arrayOf(id.toString())
            )
            event.reminder?.let { insertReminder(id, it) }
        }
    }

    /**
     * Delete event [eventId] from the device calendar.
     */
    suspend fun deleteEvent(eventId: String): Result<Unit> = runCatching {
        requireWrite()
        val id = eventId.toLongOrNull() ?: throw IllegalArgumentException("Not a calendar event id: $eventId")
        val rows = withContext(Dispatchers.IO) {
            resolver().delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null)
        }
        if (rows == 0) throw NoSuchElementException("Event not found: $eventId")
    }

    /**
     * Find free slots of [duration] ms in the next [searchDays] days in which the user and every
     * participant whose calendar is visible on this device are free.
     *
     * This is a deterministic free/busy computation over device calendar data, not an AI guess:
     * busy time is every non-"free" event occurrence in the user's own calendars plus the calendars
     * owned by a participant (a participant is matched by the calendar's owner account, e.g. a
     * colleague's shared Google calendar). Participants with no calendar on the device are listed in
     * [MeetingSuggestions.participantsWithoutCalendar], because their availability is unknown.
     * [MeetingPreferences.minBreakBetweenMeetings] pads every busy block; time of day and avoided days
     * filter the candidates. Slots start on quarter hours, earliest first.
     */
    suspend fun suggestMeetingTimes(
        duration: Long,
        participants: List<String>,
        preferences: MeetingPreferences,
        searchDays: Int = 7,
        maxSuggestions: Int = 5
    ): Result<MeetingSuggestions> = runCatching {
        require(duration > 0) { "Meeting duration must be positive" }
        val calendars = queryCalendars()
        val ownCalendars = calendars.filter { it.isOwnedByUser }
        val byParticipant = participants.associateWith { participant ->
            calendars.filter { it.ownerAccount.equals(participant, ignoreCase = true) }
        }
        val calendarIds = (ownCalendars + byParticipant.values.flatten()).map { it.id }.distinct()

        val now = clock()
        val windowStart = roundUpToQuarter(now)
        val windowEnd = now + searchDays * DAY_MS
        val busy = if (calendarIds.isEmpty()) emptyList()
        else queryInstances(windowStart, windowEnd, calendarIds, includeFree = false).map { it.event }

        val breakMs = preferences.minBreakBetweenMeetings * 60_000L
        val padded = busy.map { TimeSlot(it.startTime - breakMs, it.endTime + breakMs) }
        val slots = findFreeSlots(padded, windowStart, windowEnd, duration, QUARTER_HOUR_MS)
            .filter { matchesPreferences(it, preferences) }
            .take(maxSuggestions)
        MeetingSuggestions(
            slots = slots,
            participantsChecked = byParticipant.filterValues { it.isNotEmpty() }.keys.toList(),
            participantsWithoutCalendar = byParticipant.filterValues { it.isEmpty() }.keys.toList(),
            busyBlocksConsidered = busy.size
        )
    }

    /**
     * Ask the language model to draft an agenda for event [eventId].
     */
    suspend fun prepareMeeting(eventId: String): Result<MeetingPreparation> = runCatching {
        val event = queryEvent(eventId) ?: throw NoSuchElementException("Event not found: $eventId")
        val json = modelProvider().getOrThrow().askJson(
            "Help the user prepare for a meeting. Respond as JSON: {\"agenda\": string, " +
                "\"suggestedTopics\": [string], \"preparationMinutes\": integer}.",
            buildString {
                appendLine("Title: ${event.title}")
                event.description?.let { appendLine("Description: $it") }
                event.location?.let { appendLine("Location: $it") }
                appendLine("Starts: ${format(event.startTime)}, ends: ${format(event.endTime)}")
            }
        ).getOrThrow().jsonObject
        MeetingPreparation(
            eventId = eventId,
            agenda = json["agenda"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("Model did not return an agenda"),
            suggestedTopics = (json["suggestedTopics"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            relevantDocuments = emptyList(),
            preparationTime = json["preparationMinutes"]?.jsonPrimitive?.intOrNull ?: 15
        )
    }

    // ---- provider access ----

    private fun requireContext(): Context =
        context ?: throw IllegalStateException("The calendar needs an Android context; this CalendarService has none")

    private fun resolver(): ContentResolver = requireContext().contentResolver

    private fun requirePermissions(vararg permissions: String) {
        val ctx = requireContext()
        val missing = permissions.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) throw CalendarPermissionException(missing)
    }

    private fun requireRead() = requirePermissions(Manifest.permission.READ_CALENDAR)
    private fun requireWrite() = requirePermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    private suspend fun queryCalendars(): List<CalendarInfo> {
        requireRead()
        return withContext(Dispatchers.IO) {
            val projection = arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.CALENDAR_COLOR,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.OWNER_ACCOUNT,
                CalendarContract.Calendars.IS_PRIMARY
            )
            val result = mutableListOf<CalendarInfo>()
            resolver().query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val access = if (c.isNull(4)) 0 else c.getInt(4)
                    val account = c.getString(2).orEmpty()
                    val owner = c.getString(5).orEmpty()
                    result += CalendarInfo(
                        id = c.getLong(0).toString(),
                        name = c.getString(1).orEmpty(),
                        accountName = account,
                        color = if (c.isNull(3)) 0 else c.getInt(3),
                        writable = access >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
                        ownerAccount = owner,
                        isPrimary = !c.isNull(6) && c.getInt(6) != 0,
                        isOwnedByUser = access >= CalendarContract.Calendars.CAL_ACCESS_OWNER || owner.equals(account, ignoreCase = true)
                    )
                }
            } ?: throw IllegalStateException("The calendar provider is not available on this device")
            result
        }
    }

    private class Occurrence(val event: CalendarEvent, val availability: Int)

    private suspend fun queryInstances(
        start: Long,
        end: Long,
        calendarIds: List<String>?,
        includeFree: Boolean
    ): List<Occurrence> {
        requireRead()
        return withContext(Dispatchers.IO) {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                ContentUris.appendId(it, start)
                ContentUris.appendId(it, end)
            }.build()
            val projection = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.AVAILABILITY
            )
            val selection = calendarIds?.let { ids ->
                "${CalendarContract.Instances.CALENDAR_ID} IN (${ids.joinToString { "?" }})"
            }
            val occurrences = mutableListOf<Occurrence>()
            resolver().query(uri, projection, selection, calendarIds?.toTypedArray(), "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    occurrences += Occurrence(
                        CalendarEvent(
                            id = c.getLong(0).toString(),
                            calendarId = c.getLong(1).toString(),
                            title = c.getString(2).orEmpty(),
                            description = c.getString(3),
                            startTime = c.getLong(4),
                            endTime = c.getLong(5),
                            location = c.getString(6)?.takeIf { it.isNotBlank() },
                            reminder = null
                        ),
                        availability = if (c.isNull(7)) CalendarContract.Events.AVAILABILITY_BUSY else c.getInt(7)
                    )
                }
            } ?: throw IllegalStateException("The calendar provider is not available on this device")
            val reminders = queryReminders(occurrences.map { it.event.id }.distinct())
            occurrences
                .filter { it.event.startTime < end && it.event.endTime > start }
                .filter { includeFree || it.availability != CalendarContract.Events.AVAILABILITY_FREE }
                .map { Occurrence(it.event.copy(reminder = reminders[it.event.id]), it.availability) }
                .sortedBy { it.event.startTime }
        }
    }

    /** Earliest reminder (largest minutes-before) per event id. */
    private fun queryReminders(eventIds: List<String>): Map<String, Int> {
        if (eventIds.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Int>()
        eventIds.chunked(500).forEach { chunk ->
            resolver().query(
                CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders.EVENT_ID, CalendarContract.Reminders.MINUTES),
                "${CalendarContract.Reminders.EVENT_ID} IN (${chunk.joinToString { "?" }})",
                chunk.toTypedArray(),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0).toString()
                    val minutes = c.getInt(1)
                    result[id] = maxOf(result[id] ?: minutes, minutes)
                }
            }
        }
        return result
    }

    private suspend fun queryEvent(eventId: String): CalendarEvent? {
        requireRead()
        val id = eventId.toLongOrNull() ?: return null
        return withContext(Dispatchers.IO) {
            resolver().query(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
                arrayOf(
                    CalendarContract.Events.CALENDAR_ID,
                    CalendarContract.Events.TITLE,
                    CalendarContract.Events.DESCRIPTION,
                    CalendarContract.Events.DTSTART,
                    CalendarContract.Events.DTEND,
                    CalendarContract.Events.EVENT_LOCATION
                ),
                null, null, null
            )?.use { c ->
                if (!c.moveToFirst()) return@use null
                CalendarEvent(
                    id = eventId,
                    calendarId = c.getLong(0).toString(),
                    title = c.getString(1).orEmpty(),
                    description = c.getString(2),
                    startTime = c.getLong(3),
                    endTime = if (c.isNull(4)) c.getLong(3) else c.getLong(4),
                    location = c.getString(5)?.takeIf { it.isNotBlank() },
                    reminder = queryReminders(listOf(eventId))[eventId]
                )
            }
        }
    }

    private fun eventValues(event: CalendarEvent) = ContentValues().apply {
        event.calendarId.toLongOrNull()?.let { put(CalendarContract.Events.CALENDAR_ID, it) }
        put(CalendarContract.Events.TITLE, event.title)
        put(CalendarContract.Events.DESCRIPTION, event.description)
        put(CalendarContract.Events.DTSTART, event.startTime)
        put(CalendarContract.Events.DTEND, event.endTime)
        put(CalendarContract.Events.EVENT_LOCATION, event.location)
        put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
    }

    private suspend fun insertEvent(event: CalendarEvent): String {
        require(event.endTime >= event.startTime) { "Event ends before it starts" }
        val calendarId = event.calendarId.toLongOrNull()
            ?: throw IllegalArgumentException("Not a device calendar id: ${event.calendarId}")
        return withContext(Dispatchers.IO) {
            val uri = resolver().insert(CalendarContract.Events.CONTENT_URI, eventValues(event).apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
            }) ?: throw IllegalStateException("The calendar provider refused the event")
            val id = ContentUris.parseId(uri)
            event.reminder?.let { insertReminder(id, it) }
            id.toString()
        }
    }

    private fun insertReminder(eventId: Long, minutes: Int) {
        resolver().insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
            put(CalendarContract.Reminders.EVENT_ID, eventId)
            put(CalendarContract.Reminders.MINUTES, minutes)
            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
        }) ?: throw IllegalStateException("The calendar provider refused the reminder")
    }

    // ---- scheduling helpers ----

    private fun matchesPreferences(slot: TimeSlot, preferences: MeetingPreferences): Boolean {
        val start = ZonedDateTime.ofInstant(Instant.ofEpochMilli(slot.startTime), zone)
        val end = ZonedDateTime.ofInstant(Instant.ofEpochMilli(slot.endTime - 1), zone)
        val (fromHour, untilHour) = when (preferences.preferredTimeOfDay.lowercase()) {
            "morning" -> 8 to 12
            "afternoon" -> 12 to 17
            "evening" -> 17 to 21
            else -> 8 to 18
        }
        val hourOk = start.hour >= fromHour && start.toLocalDate() == end.toLocalDate() && end.hour < untilHour
        val day = start.dayOfWeek
        val weekend = day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY
        val dayOk = preferences.avoidDays.none { avoid ->
            avoid.equals(day.name, ignoreCase = true) || (avoid.equals("weekends", ignoreCase = true) && weekend)
        }
        return hourOk && dayOk
    }

    private fun roundUpToQuarter(millis: Long): Long =
        ((millis + QUARTER_HOUR_MS - 1) / QUARTER_HOUR_MS) * QUARTER_HOUR_MS

    private fun format(epochMillis: Long): String =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /**
     * The model parses the natural-language description relative to the current local time.
     */
    private suspend fun parseEventDetails(description: String): EventDetails {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock()), zone)
        val json = modelProvider().getOrThrow().askJson(
            "Extract a calendar event from the user's text. The current local date-time is " +
                "${now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)} (${now.dayOfWeek}, zone $zone). " +
                "Respond as JSON: {\"title\": string, \"start\": \"YYYY-MM-DDTHH:MM\" (local time), " +
                "\"durationMinutes\": integer, \"location\": string or null, \"reminderMinutes\": integer or null}. " +
                "If no duration is given use 60.",
            description
        ).getOrThrow().jsonObject
        val title = json["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Model did not extract a title")
        val startText = json["start"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Model did not extract a start time")
        val start = LocalDateTime.parse(startText.take(16)).atZone(zone).toInstant().toEpochMilli()
        val duration = json["durationMinutes"]?.jsonPrimitive?.intOrNull ?: 60

        return EventDetails(
            title = title,
            description = description,
            startTime = start,
            endTime = start + duration * 60_000L,
            location = json["location"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" },
            reminder = json["reminderMinutes"]?.jsonPrimitive?.intOrNull
        )
    }

    /** Constants and the pure free-slot search. */
    companion object {
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val QUARTER_HOUR_MS = 15 * 60 * 1000L

        /**
         * Candidate slots of [duration] starting every [step] ms in [windowStart, windowEnd] that
         * overlap none of [busy]. Overlap is `slotStart < busyEnd && slotEnd > busyStart`, so busy
         * blocks that start inside, end inside, contain or lie wholly inside a slot all exclude it.
         */
        fun findFreeSlots(
            busy: List<TimeSlot>,
            windowStart: Long,
            windowEnd: Long,
            duration: Long,
            step: Long = QUARTER_HOUR_MS
        ): List<TimeSlot> {
            require(step > 0) { "step must be positive" }
            val sorted = busy.sortedBy { it.startTime }
            val free = mutableListOf<TimeSlot>()
            var start = windowStart
            while (start + duration <= windowEnd) {
                val end = start + duration
                if (sorted.none { start < it.endTime && end > it.startTime }) free += TimeSlot(start, end)
                start += step
            }
            return free
        }
    }
}

/**
 * A calendar on the device.
 */
data class CalendarInfo(
    /** `CalendarContract.Calendars._ID`. */
    val id: String,
    /** Display name. */
    val name: String,
    /** Account the calendar is synced with. */
    val accountName: String,
    /** ARGB colour. */
    val color: Int,
    /** Whether new events can be added (contributor access or better). */
    val writable: Boolean = true,
    /** Owner account (for shared calendars, the person whose calendar it is). */
    val ownerAccount: String = "",
    /** Whether the provider marks this as the account's primary calendar. */
    val isPrimary: Boolean = false,
    /** Whether this is one of the user's own calendars rather than someone else's shared one. */
    val isOwnedByUser: Boolean = true
)

/**
 * A calendar event (or one occurrence of a recurring event).
 */
data class CalendarEvent(
    /** Provider event id; blank before insertion. */
    val id: String,
    /** Provider calendar id; blank means the default calendar. */
    val calendarId: String,
    /** Event title. */
    val title: String,
    /** Optional description. */
    val description: String?,
    /** Start, epoch millis. */
    val startTime: Long,
    /** End, epoch millis. */
    val endTime: Long,
    /** Optional location. */
    val location: String?,
    /** Alert this many minutes before the start, or null for none. */
    val reminder: Int?
)

/**
 * Event details parsed from natural language
 */
data class EventDetails(
    val title: String,
    val description: String,
    val startTime: Long,
    val endTime: Long,
    val location: String?,
    val reminder: Int?
)

/**
 * A time range, epoch millis.
 */
data class TimeSlot(
    val startTime: Long,
    val endTime: Long
)

/**
 * Meeting preferences
 */
data class MeetingPreferences(
    val preferredTimeOfDay: String, // morning, afternoon, evening
    val avoidDays: List<String>, // weekends, etc.
    val minBreakBetweenMeetings: Int // minutes
)

/**
 * Result of [CalendarService.suggestMeetingTimes].
 */
data class MeetingSuggestions(
    /** Free slots, earliest first. */
    val slots: List<TimeSlot>,
    /** Participants whose calendar on this device was included in the busy times. */
    val participantsChecked: List<String>,
    /** Participants with no calendar on this device: their availability was NOT checked. */
    val participantsWithoutCalendar: List<String>,
    /** Number of busy event occurrences taken into account. */
    val busyBlocksConsidered: Int
)

/**
 * Meeting preparation
 */
data class MeetingPreparation(
    val eventId: String,
    val agenda: String,
    val suggestedTopics: List<String>,
    val relevantDocuments: List<String>,
    val preparationTime: Int // minutes
)
