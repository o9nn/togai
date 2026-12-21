package org.ninelym.layla.calendar

import android.Manifest
import android.app.Application
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.ModelNotConfiguredException
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.ZoneOffset
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
class CalendarServiceTest {

    private val zone = ZoneOffset.UTC
    /** Monday 21 December 2026, 08:00 UTC. */
    private val now = ZonedDateTime.of(2026, 12, 21, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val hour = 3_600_000L
    private val minute = 60_000L

    private lateinit var app: Application
    private lateinit var provider: FakeCalendarProvider
    private lateinit var service: CalendarService
    private var personal = 0L
    private var aliceShared = 0L
    private var holidays = 0L

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        provider = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        holidays = provider.addCalendar("Holidays", "me@example.com", "holidays@group.calendar", Calendars.CAL_ACCESS_READ)
        personal = provider.addCalendar("Me", "me@example.com", "me@example.com", Calendars.CAL_ACCESS_OWNER, primary = true)
        aliceShared = provider.addCalendar("Alice", "me@example.com", "alice@example.com", Calendars.CAL_ACCESS_READ)
        service = CalendarService(
            context = app,
            modelProvider = { Result.failure(ModelNotConfiguredException()) },
            zone = zone,
            clock = { now }
        )
    }

    private fun grant() = shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    @Test
    fun `fails clearly without calendar permission`() = runBlocking {
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val error = service.getCalendars().exceptionOrNull()
        assertTrue(error is CalendarPermissionException)
        assertTrue((error as CalendarPermissionException).permissions.contains(Manifest.permission.READ_CALENDAR))
        assertTrue(service.createEvent(CalendarEvent("", "", "x", null, now, now + hour, null, null)).exceptionOrNull() is CalendarPermissionException)
    }

    @Test
    fun `fails clearly without a context`() = runBlocking {
        val error = CalendarService(context = null).getCalendars().exceptionOrNull()
        assertTrue(error is IllegalStateException && error.message!!.contains("context"))
    }

    @Test
    fun `lists device calendars and defaults to the primary writable one`() = runBlocking {
        grant()
        service.initialize().getOrThrow()
        val calendars = service.getCalendars().getOrThrow()
        assertEquals(setOf("Holidays", "Me", "Alice"), calendars.map { it.name }.toSet())
        assertFalse(calendars.first { it.name == "Holidays" }.writable)
        assertEquals(personal.toString(), service.getDefaultCalendarId())
        assertTrue(service.setDefaultCalendar(holidays.toString()).isFailure)
    }

    @Test
    fun `creates, reads, updates and deletes events with reminders through the provider`() = runBlocking {
        grant()
        service.initialize().getOrThrow()
        val start = now + 2 * hour
        val id = service.createEvent(CalendarEvent("", "", "Dentist", "checkup", start, start + hour, "Main St", 30)).getOrThrow()

        val stored = service.getEvents(now, now + 24 * hour).getOrThrow().single()
        assertEquals(id, stored.id)
        assertEquals("Dentist", stored.title)
        assertEquals(personal.toString(), stored.calendarId)
        assertEquals(30, stored.reminder)
        assertEquals("Main St", stored.location)

        service.updateEvent(id, stored.copy(title = "Dentist (moved)", startTime = start + hour, endTime = start + 2 * hour, reminder = null)).getOrThrow()
        val updated = service.getUpcomingEvents(5).getOrThrow().single()
        assertEquals("Dentist (moved)", updated.title)
        assertEquals(start + hour, updated.startTime)
        assertNull(updated.reminder)

        service.deleteEvent(id).getOrThrow()
        assertTrue(service.getEvents(now, now + 24 * hour).getOrThrow().isEmpty())
        assertTrue(service.deleteEvent(id).isFailure)
    }

    @Test
    fun `range queries only return overlapping occurrences`() = runBlocking {
        grant()
        provider.addEvent(personal, "Yesterday", now - 24 * hour, now - 23 * hour)
        provider.addEvent(personal, "Spanning", now - hour, now + hour)
        provider.addEvent(personal, "Next week", now + 8 * 24 * hour, now + 8 * 24 * hour + hour)
        val titles = service.getEvents(now, now + 7 * 24 * hour).getOrThrow().map { it.title }
        assertEquals(listOf("Spanning"), titles)
        val onlyAlice = service.getEvents(now - 48 * hour, now + 48 * hour, aliceShared.toString()).getOrThrow()
        assertTrue(onlyAlice.isEmpty())
    }

    @Test
    fun `suggests slots from real free-busy data including participants and short events`() = runBlocking {
        grant()
        val at = { h: Int, m: Int -> ZonedDateTime.of(2026, 12, 21, h, m, 0, 0, zone).toInstant().toEpochMilli() }
        provider.addEvent(personal, "Standup", at(9, 0), at(10, 0))
        provider.addEvent(personal, "Coffee", at(11, 5), at(11, 10)) // wholly inside 11:00-11:30
        provider.addEvent(personal, "Focus (free)", at(8, 0), at(8, 30), Events.AVAILABILITY_FREE)
        provider.addEvent(aliceShared, "Alice busy", at(10, 15), at(11, 0))
        provider.addEvent(holidays, "Holiday", at(8, 0), at(12, 0)) // not the user's or a participant's calendar

        val result = service.suggestMeetingTimes(
            duration = 30 * minute,
            participants = listOf("alice@example.com", "bob@example.com"),
            preferences = MeetingPreferences("morning", listOf("weekends"), 0)
        ).getOrThrow()

        assertEquals(listOf("alice@example.com"), result.participantsChecked)
        assertEquals(listOf("bob@example.com"), result.participantsWithoutCalendar)
        val starts = result.slots.map { ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.startTime), zone).toLocalTime().toString() }
        assertEquals(listOf("08:00", "08:15", "08:30", "11:15", "11:30"), starts)
    }

    @Test
    fun `break between meetings pads busy time`() = runBlocking {
        grant()
        val at = { h: Int, m: Int -> ZonedDateTime.of(2026, 12, 21, h, m, 0, 0, zone).toInstant().toEpochMilli() }
        provider.addEvent(personal, "Block", at(8, 30), at(11, 30))
        val result = service.suggestMeetingTimes(30 * minute, emptyList(), MeetingPreferences("any", emptyList(), 15)).getOrThrow()
        val starts = result.slots.map { ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.startTime), zone).toLocalTime().toString() }
        // 08:00-08:30 ends inside the 15-minute break before 08:30; 11:45 is the first slot after the padded block
        assertEquals("11:45", starts.first())
    }

    @Test
    fun `free slot search excludes busy blocks wholly inside a slot`() {
        val busy = listOf(TimeSlot(110, 120))
        val free = CalendarService.findFreeSlots(busy, 0, 300, 100, 50)
        assertEquals(listOf(0L, 150L, 200L), free.map { it.startTime })
    }

    @Test
    fun `natural-language events fail loudly without a model and insert nothing`() = runBlocking {
        grant()
        service.initialize().getOrThrow()
        val error = service.createEventFromNaturalLanguage("Lunch tomorrow at noon").exceptionOrNull()
        assertTrue(error is ModelNotConfiguredException)
        assertTrue(service.getEvents(now, now + 7 * 24 * hour).getOrThrow().isEmpty())
    }
}
