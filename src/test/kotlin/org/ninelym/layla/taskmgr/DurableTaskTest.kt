package org.ninelym.layla.taskmgr

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

/**
 * Durable tasks are WorkManager work running registered handlers.
 */
@RunWith(RobolectricTestRunner::class)
class DurableTaskTest {

    private lateinit var context: Context
    private lateinit var service: EnhancedTaskManagerService
    private val calls = AtomicInteger()

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        service = EnhancedTaskManagerService(context)
        DurableTaskRegistry.register("test.echo") { params -> calls.incrementAndGet(); TaskResult(true, "echo ${params["x"]}") }
        DurableTaskRegistry.register("test.refuse") { TaskResult(false, "refused") }
    }

    @After
    fun teardown() {
        DurableTaskRegistry.unregister("test.echo")
        DurableTaskRegistry.unregister("test.refuse")
    }

    private fun driver() = WorkManagerTestInitHelper.getTestDriver(context)!!

    private fun status(id: java.util.UUID) = service.getDurableTaskInfo(id).getOrThrow()!!.status

    @Test
    fun `urgent task runs through WorkManager as expedited work`() {
        val id = service.scheduleDurableTask("test.echo", mapOf("x" to "1"), TaskPriority.URGENT).getOrThrow()
        assertEquals(WorkInfo.State.SUCCEEDED, WorkManager.getInstance(context).getWorkInfoById(id).get()!!.state)
        val info = service.getDurableTaskInfo(id).getOrThrow()!!
        assertEquals(TaskExecutionStatus.COMPLETED, info.status)
        assertEquals("echo 1", info.message)
    }

    @Test
    fun `delayed task waits for its delay`() {
        val id = service.scheduleDurableTask("test.echo", mapOf("x" to "2"), delayMs = 60_000).getOrThrow()
        assertEquals(TaskExecutionStatus.QUEUED, status(id))
        assertEquals(0, calls.get())
        driver().setInitialDelayMet(id)
        assertEquals(TaskExecutionStatus.COMPLETED, status(id))
        assertEquals(1, calls.get())
    }

    @Test
    fun `constraints hold a task until they are met`() {
        val id = service.scheduleDurableTask(
            "test.echo", constraints = DurableTaskConstraints(requiresNetwork = true, requiresCharging = true)
        ).getOrThrow()
        assertEquals(TaskExecutionStatus.QUEUED, status(id))
        driver().setAllConstraintsMet(id)
        assertEquals(TaskExecutionStatus.COMPLETED, status(id))
    }

    @Test
    fun `recurring task is periodic work`() {
        val id = service.scheduleDurableTask("test.echo", recurringIntervalMs = 60_000).getOrThrow()
        // The first period runs right away, the next once the period has elapsed
        assertEquals(1, calls.get())
        assertEquals(WorkInfo.State.ENQUEUED, WorkManager.getInstance(context).getWorkInfoById(id).get()!!.state)
        driver().setPeriodDelayMet(id)
        assertEquals(2, calls.get())
        // Periodic work stays enqueued for its next period
        assertEquals(WorkInfo.State.ENQUEUED, WorkManager.getInstance(context).getWorkInfoById(id).get()!!.state)
    }

    @Test
    fun `missing handler and unsuccessful results fail the work with a reason`() {
        val missing = service.scheduleDurableTask("test.nobody").getOrThrow()
        val info = service.getDurableTaskInfo(missing).getOrThrow()!!
        assertEquals(TaskExecutionStatus.FAILED, info.status)
        assertTrue(info.message!!.contains("test.nobody"))
        val refused = service.scheduleDurableTask("test.refuse").getOrThrow()
        assertEquals("refused", service.getDurableTaskInfo(refused).getOrThrow()!!.message)
    }

    @Test
    fun `cancelled durable task does not run`() {
        val id = service.scheduleDurableTask("test.echo", delayMs = 60_000).getOrThrow()
        service.cancelDurableTask(id).getOrThrow()
        assertEquals(TaskExecutionStatus.CANCELLED, status(id))
        assertEquals(0, calls.get())
    }

    @Test
    fun `durable tasks need a context`() {
        assertTrue(EnhancedTaskManagerService().scheduleDurableTask("test.echo").isFailure)
    }
}
