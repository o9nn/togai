package org.ninelym.togai.ui.tasks

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.tasker.AdvancedTaskerWorkflowService
import org.ninelym.layla.tasker.RoomWorkflowStore
import org.ninelym.layla.tasker.TriggerType
import org.ninelym.layla.tasker.WorkflowDatabase
import org.ninelym.layla.tasker.WorkflowScheduler
import org.ninelym.layla.tasker.WorkflowStatus
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/** The Workflows screen's logic over a stored, WorkManager-scheduled workflow service. */
@RunWith(RobolectricTestRunner::class)
class WorkflowsViewModelTest {

    private lateinit var context: Context
    private lateinit var db: WorkflowDatabase
    private lateinit var service: AdvancedTaskerWorkflowService
    private val server = ChatCompletionsServer(reply = { "Stretch for five minutes." })
    private val notified = mutableListOf<String>()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        db = Room.inMemoryDatabaseBuilder(context, WorkflowDatabase::class.java).allowMainThreadQueries().build()
        service = AdvancedTaskerWorkflowService(
            modelProvider = { Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) },
            notifier = { notified += it; Result.success("n${notified.size}") },
            store = RoomWorkflowStore(db.workflowDao()),
            scheduler = WorkflowScheduler(context)
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
        server.close()
    }

    private fun <T> await(vm: WorkflowsViewModel, select: (WorkflowsUiState) -> T?): T = runBlocking {
        withTimeout(20_000) {
            var value: T? = null
            vm.state.first { value = select(it); value != null }
            value!!
        }
    }

    private fun scheduled(workflowId: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkflowScheduler.uniqueName(workflowId)).get()
            .filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `a preset is stored and scheduled, and disabling unschedules it`() {
        val vm = WorkflowsViewModel(service)
        val preset = WorkflowsViewModel.PRESETS.first { it.name == "Morning briefing" }
        vm.addPreset(preset)
        val row = await(vm) { it.rows.singleOrNull() }
        assertEquals(TriggerType.SCHEDULED, row.workflow.trigger!!.type)
        assertEquals("daily:08:00", row.workflow.trigger!!.schedule)
        assertTrue(row.workflow.persisted)
        assertEquals(1, scheduled(row.workflow.id).size)

        vm.setEnabled(row.workflow.id, false)
        await(vm) { s -> s.rows.singleOrNull()?.takeIf { !it.workflow.enabled } }
        assertTrue(scheduled(row.workflow.id).isEmpty())
    }

    @Test
    fun `a custom workflow runs now with the model and its run is in the history`() {
        val vm = WorkflowsViewModel(service)
        vm.create(NewWorkflow(name = "Break", prompt = "Suggest a quick break activity", notify = true))
        val row = await(vm) { it.rows.singleOrNull() }
        vm.runNow(row.workflow.id)
        val run = await(vm) { s -> s.rows.single().runs.firstOrNull() }
        assertEquals(WorkflowStatus.COMPLETED, run.status)
        assertEquals(listOf("Stretch for five minutes."), notified)
        assertEquals("Suggest a quick break activity", server.requests.single().messages.last().second)

        vm.delete(row.workflow.id)
        await(vm) { s -> true.takeIf { s.rows.isEmpty() } }
    }

    @Test
    fun `invalid schedules and missing fields are reported`() {
        val vm = WorkflowsViewModel(service)
        vm.create(NewWorkflow(name = "x", prompt = "y", trigger = TriggerChoice.SCHEDULED, schedule = "every:5"))
        assertTrue(vm.state.value.error!!.contains("15"))
        vm.create(NewWorkflow(name = "x", prompt = "y", trigger = TriggerChoice.SCHEDULED, schedule = "weekly"))
        assertTrue(vm.state.value.error!!.contains("every:<minutes>"))
        vm.create(NewWorkflow(name = "", prompt = "y"))
        assertEquals("Give the workflow a name", vm.state.value.error)
        vm.create(NewWorkflow(name = "x", prompt = "y", trigger = TriggerChoice.EVENT))
        assertEquals("Enter the event name", vm.state.value.error)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test
    fun `a failed run is shown with its reason`() {
        val failing = AdvancedTaskerWorkflowService(
            modelProvider = { Result.failure(org.ninelym.llm.ModelNotConfiguredException()) },
            notifier = { Result.success("n") }
        )
        val vm = WorkflowsViewModel(failing)
        vm.create(NewWorkflow(name = "Ask", prompt = "anything"))
        val row = await(vm) { it.rows.singleOrNull() }
        vm.runNow(row.workflow.id)
        val run = await(vm) { s -> s.rows.single().runs.firstOrNull() }
        assertEquals(WorkflowStatus.FAILED, run.status)
        assertTrue(vm.state.value.error!!.startsWith("Run failed"))
        assertFalse(row.workflow.persisted)
    }
}
