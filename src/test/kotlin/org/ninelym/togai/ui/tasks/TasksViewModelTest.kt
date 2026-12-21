package org.ninelym.togai.ui.tasks

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.taskmgr.AppTaskKinds
import org.ninelym.layla.taskmgr.DurableTaskInfo
import org.ninelym.layla.taskmgr.EnhancedTaskManagerService
import org.ninelym.layla.taskmgr.TaskExecutionStatus
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.RobolectricTestRunner

/** Creating, listing and cancelling background tasks from the Tasks screen. */
@RunWith(RobolectricTestRunner::class)
class TasksViewModelTest {

    private lateinit var context: Context
    private lateinit var manager: EnhancedTaskManagerService
    private val server = ChatCompletionsServer(reply = { "Bring an umbrella." })
    private val notifications = mutableListOf<Pair<String, String>>()
    private var saves = 0
    private lateinit var kinds: AppTaskKinds

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        manager = EnhancedTaskManagerService(context)
        kinds = AppTaskKinds(
            notify = { title, body -> notifications += title to body; Result.success("n") },
            saveEngine = { saves++; Result.success(Unit) },
            embedMemories = { Result.success(2) },
            modelProvider = { Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) }
        ).also { it.register() }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        manager.shutdown()
        server.close()
    }

    private fun viewModel() = TasksViewModel(manager, kinds, manager.observeDurableTasks(), pollMs = 20)

    private fun <T> await(vm: TasksViewModel, select: (TasksUiState) -> T?): T = runBlocking {
        withTimeout(20_000) {
            var value: T? = null
            vm.state.first { value = select(it); value != null }
            value!!
        }
    }

    @Test
    fun `a durable task asks the model, notifies the answer and is listed as completed`() {
        val vm = viewModel()
        vm.create(NewTask(AppTaskKinds.ASK_MODEL, prompt = "Will it rain in Lisbon?", mode = TaskMode.DURABLE))
        assertTrue(vm.state.value.message!!.startsWith("Scheduled"))
        val done = await(vm) { s -> s.durable.singleOrNull()?.takeIf { it.status == TaskExecutionStatus.COMPLETED } }
        assertEquals(AppTaskKinds.ASK_MODEL, done.type)
        assertEquals("Bring an umbrella.", done.message)
        assertEquals("Task: Will it rain in Lisbon?" to "Bring an umbrella.", notifications.single())
        assertEquals("Will it rain in Lisbon?", server.requests.single().messages.last().second)
    }

    @Test
    fun `a delayed repeating durable task can be cancelled`() {
        val vm = viewModel()
        vm.create(NewTask(AppTaskKinds.SAVE_ENGINE, mode = TaskMode.DURABLE, delayMinutes = 60, repeatMinutes = 30))
        val queued: DurableTaskInfo = await(vm) { s -> s.durable.singleOrNull()?.takeIf { it.status == TaskExecutionStatus.QUEUED } }
        assertEquals(30 * 60_000L, queued.periodicIntervalMs)
        vm.cancelDurable(queued.id)
        await(vm) { s -> s.durable.singleOrNull()?.takeIf { it.status == TaskExecutionStatus.CANCELLED } }
        assertEquals(0, saves)
    }

    @Test
    fun `invalid tasks are rejected with a reason`() {
        val vm = viewModel()
        vm.create(NewTask(AppTaskKinds.ASK_MODEL, prompt = " "))
        assertEquals("Enter a prompt", vm.state.value.error)
        vm.create(NewTask(AppTaskKinds.SAVE_ENGINE, repeatMinutes = 5))
        assertTrue(vm.state.value.error!!.contains("15 minutes"))
        vm.create(NewTask(AppTaskKinds.SAVE_ENGINE, mode = TaskMode.IN_PROCESS, repeatMinutes = 30))
        assertEquals("Only durable tasks can repeat", vm.state.value.error)
        assertTrue(runBlocking { WorkManager.getInstance(context).getWorkInfosByTag(EnhancedTaskManagerService.TAG_DURABLE).get() }.isEmpty())
    }

    @Test
    fun `in-process tasks run, appear in the history and can be cancelled`() {
        val vm = viewModel()
        vm.create(NewTask(AppTaskKinds.EMBED_MEMORIES, mode = TaskMode.IN_PROCESS))
        val run = await(vm) { s -> s.history.firstOrNull() }
        assertEquals(TaskExecutionStatus.COMPLETED, run.status)
        assertEquals("Indexed 2 memories", run.result.message)

        vm.create(NewTask(AppTaskKinds.SAVE_ENGINE, mode = TaskMode.IN_PROCESS, delayMinutes = 60))
        val waiting = await(vm) { s -> s.inProcess.firstOrNull { it.status == TaskExecutionStatus.QUEUED } }
        vm.cancelInProcess(waiting.id)
        await(vm) { s -> s.inProcess.firstOrNull { it.id == waiting.id && it.status == TaskExecutionStatus.CANCELLED } }
        vm.clearFinished()
        assertTrue(vm.state.value.inProcess.isEmpty())
        assertEquals(0, saves)
    }

    @Test
    fun `a task without a configured model fails loudly`() = runBlocking {
        val noModel = AppTaskKinds({ _, _ -> Result.success("n") }, { Result.success(Unit) }, { Result.success(0) },
            modelProvider = { Result.failure(org.ninelym.llm.ModelNotConfiguredException()) })
        assertTrue(runCatching { noModel.run(AppTaskKinds.ASK_MODEL, mapOf(AppTaskKinds.PARAM_PROMPT to "hi")) }.isFailure)
        assertEquals(false, noModel.run("app.nope", emptyMap()).success)
    }
}
