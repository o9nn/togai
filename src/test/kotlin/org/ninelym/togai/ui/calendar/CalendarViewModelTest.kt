package org.ninelym.togai.ui.calendar

import android.Manifest
import android.app.Application
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.calendar.CalendarService
import org.ninelym.layla.calendar.FakeCalendarProvider
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** The Calendar screen's logic against a calendar provider and a served model. */
@RunWith(RobolectricTestRunner::class)
class CalendarViewModelTest {

    private val zone = ZoneOffset.UTC
    /** Monday 21 December 2026, 08:00 UTC. */
    private val now = ZonedDateTime.of(2026, 12, 21, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val hour = 3_600_000L

    private lateinit var app: Application
    private lateinit var provider: FakeCalendarProvider
    private val server = ChatCompletionsServer(reply = {
        """{"title": "Lunch with Ana", "start": "2026-12-25T13:00", "durationMinutes": 90, "location": "Rosa's", "reminderMinutes": 15}"""
    })
    private var personal = 0L

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        app = ApplicationProvider.getApplicationContext()
        provider = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        personal = provider.addCalendar("Me", "me@example.com", "me@example.com", Calendars.CAL_ACCESS_OWNER, primary = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        server.close()
    }

    private fun viewModel() = CalendarViewModel(
        CalendarService(app, { Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) }, zone, clock = { now }),
        zone
    )

    private fun grant() = shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    private fun <T> await(vm: CalendarViewModel, select: (CalendarUiState) -> T?): T = runBlocking {
        withTimeout(20_000) {
            var value: T? = null
            vm.state.first { value = select(it); value != null }
            value!!
        }
    }

    @Test
    fun `without permission the screen asks for calendar access, and loads once granted`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val vm = viewModel()
        val missing = await(vm) { it.missingPermissions.takeIf { m -> m.isNotEmpty() } }
        assertTrue(Manifest.permission.READ_CALENDAR in missing)

        vm.onPermissionsResult(mapOf(Manifest.permission.READ_CALENDAR to false, Manifest.permission.WRITE_CALENDAR to false))
        assertEquals(2, vm.state.value.missingPermissions.size)

        grant()
        provider.addEvent(personal, "Standup", now + hour, now + 2 * hour)
        vm.onPermissionsResult(mapOf(Manifest.permission.READ_CALENDAR to true, Manifest.permission.WRITE_CALENDAR to true))
        val events = await(vm) { s -> s.events.takeIf { s.missingPermissions.isEmpty() && !s.loading && it.isNotEmpty() } }
        assertEquals(listOf("Standup"), events.map { it.title })
        assertEquals(personal.toString(), vm.state.value.defaultCalendarId)
    }

    @Test
    fun `natural language is parsed into a draft that is only inserted when confirmed`() {
        grant()
        val vm = viewModel()
        await(vm) { s -> true.takeIf { !s.loading } }
        vm.parse("lunch with Ana on Christmas at 1pm at Rosa's, remind me 15 min before")
        val draft = await(vm) { it.draft }
        assertTrue(draft.fromModel)
        assertEquals("Lunch with Ana", draft.title)
        assertEquals("2026-12-25 13:00", draft.start)
        assertEquals("90", draft.durationMinutes)
        assertTrue("nothing inserted before confirmation", provider.db.rawQuery("SELECT * FROM events", null).use { it.count } == 0)

        // The user corrects the time before adding it
        vm.updateDraft(draft.copy(start = "2026-12-25 12:30"))
        vm.confirmDraft()
        val events = await(vm) { s -> s.events.takeIf { s.draft == null && it.isNotEmpty() } }
        val event = events.single()
        assertEquals("Lunch with Ana", event.title)
        assertEquals(ZonedDateTime.of(2026, 12, 25, 12, 30, 0, 0, zone).toInstant().toEpochMilli(), event.startTime)
        assertEquals(event.startTime + 90 * 60_000L, event.endTime)
        assertEquals("Rosa's", event.location)
        assertEquals(15, event.reminder)
        assertTrue(server.requests.single().messages.last().second.contains("Rosa's"))
    }

    @Test
    fun `invalid draft fields are reported, not written`() {
        grant()
        val vm = viewModel()
        await(vm) { s -> true.takeIf { !s.loading } }
        vm.newDraft(now + hour)
        vm.updateDraft(vm.state.value.draft!!.copy(title = "Gym", start = "tomorrow"))
        vm.confirmDraft()
        assertTrue(vm.state.value.error!!.contains("Start must look like"))
        assertTrue(vm.state.value.draft != null)
    }

    @Test
    fun `events can be edited and deleted`() {
        grant()
        provider.addEvent(personal, "Dentist", now + 2 * hour, now + 3 * hour)
        val vm = viewModel()
        val event = await(vm) { it.events.singleOrNull() }
        vm.edit(event)
        vm.updateDraft(vm.state.value.draft!!.copy(title = "Dentist (moved)", durationMinutes = "30"))
        vm.confirmDraft()
        val updated = await(vm) { s -> s.events.singleOrNull()?.takeIf { it.title == "Dentist (moved)" } }
        assertEquals(updated.startTime + 30 * 60_000L, updated.endTime)

        vm.delete(updated)
        await(vm) { s -> true.takeIf { s.events.isEmpty() && s.message?.startsWith("Deleted") == true } }
    }

    @Test
    fun `find a time skips busy blocks and a slot becomes a draft`() {
        grant()
        // Busy 09:00-12:00 today; working hours start at 08:00
        provider.addEvent(personal, "Workshop", now + hour, now + 4 * hour)
        val vm = viewModel()
        await(vm) { s -> true.takeIf { !s.loading } }
        vm.findTime(FindTimeRequest(durationMinutes = 60, participants = listOf("bob@example.com"), breakMinutes = 0, avoidWeekends = true))
        val suggestions = await(vm) { it.suggestions }
        assertEquals(listOf("bob@example.com"), suggestions.participantsWithoutCalendar)
        val first = suggestions.slots.first()
        assertTrue(first.endTime <= now + hour || first.startTime >= now + 4 * hour)
        vm.useSlot(first)
        val draft = vm.state.value.draft!!
        assertNull(draft.eventId)
        assertEquals("60", draft.durationMinutes)
        assertEquals(EventDraft.formatTime(first.startTime, zone), draft.start)
    }

    @Test
    fun `parse failure without a model is shown and creates nothing`() {
        grant()
        val vm = CalendarViewModel(CalendarService(app, { Result.failure(org.ninelym.llm.ModelNotConfiguredException()) }, zone, clock = { now }), zone)
        await(vm) { s -> true.takeIf { !s.loading } }
        vm.parse("tea tomorrow")
        val error = await(vm) { s -> s.error.takeIf { !s.parsing } }
        assertTrue(error.isNotBlank())
        assertNull(vm.state.value.draft)
        runBlocking { delay(10) }
    }
}
