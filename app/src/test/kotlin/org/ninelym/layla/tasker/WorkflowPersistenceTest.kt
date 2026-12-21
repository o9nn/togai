package org.ninelym.layla.tasker

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
class WorkflowPersistenceTest {

    private lateinit var context: Context
    private lateinit var db: WorkflowDatabase
    private lateinit var store: RoomWorkflowStore
    private lateinit var scheduler: WorkflowScheduler
    private val notified = mutableListOf<String>()
    private val originalProvider = AdvancedTaskerWorkflowService.workerServiceProvider

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        db = Room.inMemoryDatabaseBuilder(context, WorkflowDatabase::class.java).allowMainThreadQueries().build()
        store = RoomWorkflowStore(db.workflowDao())
        scheduler = WorkflowScheduler(context)
    }

    @After
    fun teardown() {
        db.close()
        AdvancedTaskerWorkflowService.workerServiceProvider = originalProvider
    }

    private fun newService(maxSteps: Int = AdvancedTaskerWorkflowService.DEFAULT_MAX_STEPS) = AdvancedTaskerWorkflowService(
        modelProvider = { Result.failure(org.ninelym.llm.ModelNotConfiguredException()) },
        notifier = { message -> notified += message; Result.success("n${notified.size}") },
        store = store,
        scheduler = scheduler,
        maxSteps = maxSteps
    )

    private val branchingSteps = listOf(
        WorkflowStep("mode", "Set mode", WorkflowAction.SetVariable("mode", 2)),
        WorkflowStep(
            "check", "Mode two?", WorkflowAction.SendNotification("mode is two"),
            condition = WorkflowCondition.VariableEquals("mode", 2), elseBranch = 3
        ),
        WorkflowStep("skipped", "Never", WorkflowAction.SendNotification("not two"), nextStep = 3, condition = WorkflowCondition.VariableContains("mode", "x")),
        WorkflowStep("ai", "Ask", WorkflowAction.AIInference("Hi {{mode}}"), condition = WorkflowCondition.AIDecision("ok?")),
        WorkflowStep("wait", "Pause", WorkflowAction.Delay(1), condition = WorkflowCondition.TimeBasedCondition(0, 23)),
        WorkflowStep("flag", "Flag", WorkflowAction.SetVariable("done", true))
    )

    @Test
    fun `steps survive the codec unchanged`() {
        assertEquals(branchingSteps, WorkflowCodec.decodeSteps(WorkflowCodec.encodeSteps(branchingSteps)))
        assertFalse(WorkflowCodec.isPersistable(listOf(WorkflowStep("c", "c", WorkflowAction.Custom { 1 }))))
    }

    @Test
    fun `workflows and run history survive a new service instance`() = runBlocking {
        val first = newService()
        val steps = listOf(
            WorkflowStep("mode", "Set mode", WorkflowAction.SetVariable("mode", 2)),
            WorkflowStep("notify", "Notify", WorkflowAction.SendNotification("mode {{mode}}"), condition = WorkflowCondition.VariableEquals("mode", 2))
        )
        val workflow = first.createWorkflow("Morning", "desc", steps, WorkflowTrigger(TriggerType.EVENT_BASED, event = "wake"))
        assertTrue(workflow.persisted)
        val run = first.executeWorkflow(workflow.id).getOrThrow()
        assertEquals(WorkflowStatus.COMPLETED, run.status)
        assertEquals(listOf("mode 2"), notified)

        val second = newService()
        second.initialize().getOrThrow()
        val reloaded = second.getWorkflow(workflow.id)!!
        assertEquals(workflow, reloaded)
        assertEquals(listOf(run.id), second.getWorkflowHistory(workflow.id).map { it.id })
        assertEquals(1, second.analyzeWorkflow(workflow.id).totalExecutions)

        // Event triggers run the stored workflow
        val fired = second.fireEvent("wake")
        assertEquals(1, fired.size)
        assertEquals(WorkflowStatus.COMPLETED, fired.single().getOrThrow().status)

        second.deleteWorkflow(workflow.id).getOrThrow()
        val third = newService()
        third.initialize().getOrThrow()
        assertTrue(third.workflows.value.isEmpty())
    }

    @Test
    fun `custom-code workflows stay in memory and cannot be scheduled`() = runBlocking {
        val service = newService()
        val custom = service.createWorkflow("Custom", "", listOf(WorkflowStep("c", "c", WorkflowAction.Custom { "ran" })))
        assertFalse(custom.persisted)
        assertTrue(db.workflowDao().getWorkflows().isEmpty())
        assertEquals(WorkflowStatus.COMPLETED, service.executeWorkflow(custom.id).getOrThrow().status)
        val error = runCatching {
            service.createWorkflow("Custom", "", listOf(WorkflowStep("c", "c", WorkflowAction.Custom { 1 })),
                WorkflowTrigger(TriggerType.SCHEDULED, schedule = "every:30"))
        }.exceptionOrNull()
        assertTrue(error is WorkflowNotPersistableException)
    }

    @Test
    fun `scheduled trigger becomes periodic work that runs the workflow`() = runBlocking {
        val service = newService()
        AdvancedTaskerWorkflowService.workerServiceProvider = { service }
        val workflow = service.createWorkflow(
            "Hourly", "", listOf(WorkflowStep("n", "Notify", WorkflowAction.SendNotification("tick"))),
            WorkflowTrigger(TriggerType.SCHEDULED, schedule = "every:60")
        )
        val work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkflowScheduler.uniqueName(workflow.id)).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertTrue(notified.isEmpty())
        WorkManagerTestInitHelper.getTestDriver(context)!!.setPeriodDelayMet(work.id)
        assertEquals(listOf("tick"), notified)
        assertEquals(WorkflowStatus.COMPLETED, service.getWorkflowHistory(workflow.id).single().status)

        // Disabling and deleting cancel the schedule
        service.setWorkflowEnabled(workflow.id, false).getOrThrow()
        assertEquals(WorkInfo.State.CANCELLED,
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkflowScheduler.uniqueName(workflow.id)).get().single().state)
    }

    @Test
    fun `stored scheduled workflows are rescheduled on initialize`() = runBlocking {
        val workflow = newService().createWorkflow(
            "Daily", "", listOf(WorkflowStep("n", "Notify", WorkflowAction.SendNotification("hi"))),
            WorkflowTrigger(TriggerType.SCHEDULED, schedule = "daily:07:30")
        )
        WorkManager.getInstance(context).cancelUniqueWork(WorkflowScheduler.uniqueName(workflow.id)).result.get()
        newService().initialize().getOrThrow()
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkflowScheduler.uniqueName(workflow.id)).get()
        assertTrue(infos.any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `queued one-off run executes the workflow with variables`() = runBlocking {
        val service = newService()
        AdvancedTaskerWorkflowService.workerServiceProvider = { service }
        val workflow = service.createWorkflow("Push", "", listOf(WorkflowStep("n", "Notify", WorkflowAction.SendNotification("hello {{city}}"))))
        scheduler.enqueueRun(workflow.id, mapOf("city" to "Oslo"))
        assertEquals(listOf("hello Oslo"), notified)
    }

    @Test
    fun `invalid schedules and triggers are rejected`() = runBlocking {
        val service = newService()
        val step = listOf(WorkflowStep("n", "n", WorkflowAction.SendNotification("x")))
        assertTrue(runCatching { service.createWorkflow("a", "", step, WorkflowTrigger(TriggerType.SCHEDULED, schedule = "every:5")) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.createWorkflow("a", "", step, WorkflowTrigger(TriggerType.SCHEDULED, schedule = "weekly")) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.createWorkflow("a", "", step, WorkflowTrigger(TriggerType.CONDITION_BASED)) }.exceptionOrNull() is IllegalArgumentException)
        val noScheduler = AdvancedTaskerWorkflowService(notifier = { Result.success("") })
        assertTrue(runCatching { noScheduler.createWorkflow("a", "", step, WorkflowTrigger(TriggerType.SCHEDULED, schedule = "every:15")) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { service.createWorkflow("a", "", listOf(WorkflowStep("n", "n", WorkflowAction.Delay(1), nextStep = 7))) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(WorkflowSchedule.DailyAt(LocalTime.of(7, 30)), WorkflowSchedule.parse("daily:07:30"))
        assertEquals(WorkflowSchedule.Once(42), WorkflowSchedule.parse("once:42"))
    }

    @Test
    fun `a looping workflow is stopped by the step limit`() = runBlocking {
        val service = newService(maxSteps = 20)
        val workflow = service.createWorkflow(
            "Loop", "", listOf(
                WorkflowStep("a", "a", WorkflowAction.SetVariable("x", 1)),
                WorkflowStep("b", "b", WorkflowAction.SetVariable("y", 2), nextStep = 0)
            )
        )
        val run = service.executeWorkflow(workflow.id).getOrThrow()
        assertEquals(WorkflowStatus.FAILED, run.status)
        assertTrue(run.error!!.contains("exceeded 20 steps"))
    }
}
