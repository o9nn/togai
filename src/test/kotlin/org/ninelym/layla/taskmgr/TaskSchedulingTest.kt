package org.ninelym.layla.taskmgr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-process queue semantics: priority order, real concurrency up to the limit, and recurring tasks
 * that re-run without being duplicated.
 */
class TaskSchedulingTest {

    private lateinit var service: EnhancedTaskManagerService

    @Before
    fun setup() {
        service = EnhancedTaskManagerService()
        runBlocking { service.initialize().getOrThrow() }
    }

    @After
    fun teardown() {
        service.shutdown()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) { while (!condition()) delay(10) }
    }

    @Test
    fun `runs the highest priority ready task first`() = runBlocking {
        service.setMaxConcurrentTasks(1)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        service.scheduleTask("blocker", TaskPriority.LOW) { started.complete(Unit); gate.await(); TaskResult(true, "") }
        started.await()

        val order = Collections.synchronizedList(mutableListOf<String>())
        listOf(TaskPriority.LOW, TaskPriority.NORMAL, TaskPriority.URGENT, TaskPriority.HIGH).forEach { priority ->
            service.scheduleTask(priority.name, priority) { order += priority.name; TaskResult(true, "") }.getOrThrow()
        }
        gate.complete(Unit)
        waitUntil { order.size == 4 }
        assertEquals(listOf("URGENT", "HIGH", "NORMAL", "LOW"), order.toList())
    }

    @Test
    fun `runs up to the concurrency limit at the same time and no more`() = runBlocking {
        service.setMaxConcurrentTasks(3)
        val gate = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val ids = (1..5).map { i ->
            service.scheduleTask("t$i") {
                peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                gate.await()
                running.decrementAndGet()
                TaskResult(true, "done $i")
            }.getOrThrow()
        }
        waitUntil { running.get() == 3 }
        delay(150)
        assertEquals(3, peak.get())
        assertEquals(3, service.getQueueStatistics().runningTasks)
        assertEquals(2, service.getQueueStatistics().queuedTasks)
        gate.complete(Unit)
        waitUntil { ids.all { service.getTaskStatus(it) == TaskExecutionStatus.COMPLETED } }
        assertEquals(3, peak.get())
        assertEquals(5, service.getTaskHistory().size)
    }

    @Test
    fun `recurring task re-runs without duplicating itself`() = runBlocking {
        service.setMaxConcurrentTasks(5)
        val runs = AtomicInteger()
        val concurrent = AtomicInteger()
        val peak = AtomicInteger()
        val id = service.scheduleTask("tick", recurring = true, interval = 20) {
            peak.accumulateAndGet(concurrent.incrementAndGet(), ::maxOf)
            delay(5)
            concurrent.decrementAndGet()
            runs.incrementAndGet()
            TaskResult(true, "tick")
        }.getOrThrow()
        waitUntil { runs.get() >= 5 }
        assertEquals(1, peak.get())
        assertEquals(1, service.getAllTasks().size)
        service.cancelTask(id).getOrThrow()
        val after = runs.get()
        delay(100)
        assertTrue("cancelled recurring task kept running", runs.get() <= after + 1)
        assertEquals(TaskExecutionStatus.CANCELLED, service.getTaskStatus(id))
    }

    @Test
    fun `delayed task waits until it is due`() = runBlocking {
        val ran = CompletableDeferred<Long>()
        val start = System.currentTimeMillis()
        service.scheduleTask("later", executeAfter = 200) { ran.complete(System.currentTimeMillis()); TaskResult(true, "") }
        val at = withTimeout(5_000) { ran.await() }
        assertTrue(at - start >= 190)
    }

    @Test
    fun `failed task is recorded as failed`() = runBlocking {
        val id = service.scheduleTask("boom") { error("kaput") }.getOrThrow()
        waitUntil { service.getTaskStatus(id) == TaskExecutionStatus.FAILED }
        assertTrue(service.getTaskHistory().single().result.message.contains("kaput"))
    }

    @Test
    fun `cancelling a running task stops it`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val id = service.scheduleTask("long") { started.complete(Unit); delay(60_000); TaskResult(true, "") }.getOrThrow()
        started.await()
        service.cancelTask(id).getOrThrow()
        waitUntil { service.getTaskHistory().isNotEmpty() }
        assertEquals(TaskExecutionStatus.CANCELLED, service.getTaskStatus(id))
    }
}
