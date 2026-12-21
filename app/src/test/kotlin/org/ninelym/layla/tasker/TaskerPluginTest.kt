package org.ninelym.layla.tasker

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.tasker.plugin.TaskerEventEditActivity
import org.ninelym.layla.tasker.plugin.TaskerFireReceiver
import org.ninelym.layla.tasker.plugin.TaskerPluginContract
import org.ninelym.layla.tasker.plugin.TaskerQueryReceiver
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.ModelNotConfiguredException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TaskerPluginTest {

    private lateinit var app: Application
    private lateinit var service: TaskerPluginService
    private val originalProvider = TaskerPluginService.workerServiceProvider

    /** Present but never asked anything: these tests only check that a model is available. */
    private val availableModel = object : LanguageModel {
        override val modelId = "available"
        override suspend fun chat(messages: List<ChatMessage>, options: GenerationOptions, onToken: ((String) -> Unit)?) =
            Result.failure<String>(UnsupportedOperationException("not used"))
    }

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        service = TaskerPluginService(modelProvider = { Result.failure(ModelNotConfiguredException()) }, context = app)
        service.registerAction(TaskerAction("echo", "Echo", "Repeat text", listOf("text")) { params ->
            params["text"]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("text is required")
        })
        TaskerPluginService.workerServiceProvider = { service }
    }

    @After
    fun teardown() {
        TaskerPluginService.workerServiceProvider = originalProvider
    }

    private fun broadcasts(action: String) = shadowOf(app).broadcastIntents.filter { it.action == action }

    private fun fireIntent(bundle: Bundle?, completion: Intent?) = Intent(TaskerPluginContract.ACTION_FIRE_SETTING).apply {
        bundle?.let { putExtra(TaskerPluginContract.EXTRA_BUNDLE, it) }
        completion?.let { putExtra(TaskerPluginContract.EXTRA_PLUGIN_COMPLETION_INTENT, it.toUri(Intent.URI_INTENT_SCHEME)) }
    }

    private val done = "net.dinglisch.android.tasker.PLUGIN_DONE_TEST"
    private fun completion() = Intent(done).setPackage("net.dinglisch.android.taskerm").putExtra("instance", 7)

    @Test
    fun `action bundle round-trips and lets Tasker replace variables in parameters`() {
        val config = TaskerPluginContract.ActionConfig("ai_inference", mapOf("prompt" to "Hello %name", "context" to ""))
        val bundle = TaskerPluginContract.actionBundle(config)
        assertEquals(config, TaskerPluginContract.readAction(bundle))
        val replaceKeys = bundle.getString(TaskerPluginContract.BUNDLE_KEY_VARIABLE_REPLACE_STRINGS)!!.split(" ").toSet()
        assertEquals(setOf(TaskerPluginContract.KEY_PARAM_PREFIX + "prompt", TaskerPluginContract.KEY_PARAM_PREFIX + "context"), replaceKeys)
        assertNull(TaskerPluginContract.readAction(Bundle()))
        assertNull(TaskerPluginContract.readAction(Bundle().apply { putString(TaskerPluginContract.KEY_ACTION_ID, "x"); putInt(TaskerPluginContract.KEY_VERSION, 99) }))
    }

    @Test
    fun `edit result carries bundle, blurb, relevant variables and timeout`() {
        val result = TaskerPluginContract.actionEditResult(TaskerPluginContract.ActionConfig("echo", mapOf("text" to "hi")), "Echo")
        assertEquals("echo", TaskerPluginContract.readAction(result.getBundleExtra(TaskerPluginContract.EXTRA_BUNDLE))!!.actionId)
        assertEquals("Echo - text: hi", result.getStringExtra(TaskerPluginContract.EXTRA_STRING_BLURB))
        assertTrue(result.getStringArrayExtra(TaskerPluginContract.EXTRA_RELEVANT_VARIABLES)!!.single().startsWith("%layla_result\n"))
        assertTrue(result.getIntExtra(TaskerPluginContract.EXTRA_REQUESTED_TIMEOUT, 0) > 0)
    }

    @Test
    fun `fire setting runs the action and returns the result variable to Tasker`() {
        val bundle = TaskerPluginContract.actionBundle(TaskerPluginContract.ActionConfig("echo", mapOf("text" to "hello")))
        TaskerFireReceiver().onReceive(app, fireIntent(bundle, completion()))
        val reply = broadcasts(done).single()
        assertEquals("net.dinglisch.android.taskerm", reply.`package`)
        assertEquals(7, reply.getIntExtra("instance", 0))
        assertEquals(Activity.RESULT_OK, reply.getIntExtra(TaskerPluginContract.EXTRA_RESULT_CODE, 0))
        assertEquals("hello", reply.getBundleExtra(TaskerPluginContract.EXTRA_VARIABLES_BUNDLE)!!.getString("%layla_result"))
    }

    @Test
    fun `failing action reports an error message to Tasker`() {
        val bundle = TaskerPluginContract.actionBundle(TaskerPluginContract.ActionConfig("echo", mapOf("text" to "")))
        TaskerFireReceiver().onReceive(app, fireIntent(bundle, completion()))
        val reply = broadcasts(done).single()
        assertEquals(TaskerPluginContract.RESULT_CODE_FAILED, reply.getIntExtra(TaskerPluginContract.EXTRA_RESULT_CODE, 0))
        assertTrue(reply.getBundleExtra(TaskerPluginContract.EXTRA_VARIABLES_BUNDLE)!!.getString("%errmsg")!!.contains("text is required"))
    }

    @Test
    fun `invalid bundle is rejected immediately`() {
        TaskerFireReceiver().onReceive(app, fireIntent(Bundle().apply { putString("foreign", "x") }, completion()))
        val reply = broadcasts(done).single()
        assertEquals(TaskerPluginContract.RESULT_CODE_FAILED, reply.getIntExtra(TaskerPluginContract.EXTRA_RESULT_CODE, 0))
    }

    @Test
    fun `triggering an event asks Tasker to query with the event data`() {
        service.triggerEvent(TaskerPluginService.EVENT_TASK_COMPLETE, mapOf("taskId" to "t1", "result" to "ok")).getOrThrow()
        val request = broadcasts(TaskerPluginContract.ACTION_REQUEST_QUERY).single()
        assertEquals(TaskerEventEditActivity::class.java.name, request.getStringExtra(TaskerPluginContract.EXTRA_STRING_ACTIVITY_CLASS_NAME))
        val passThrough = request.getBundleExtra(TaskerPluginContract.EXTRA_PASS_THROUGH_DATA)!!
        assertEquals(TaskerPluginService.EVENT_TASK_COMPLETE, passThrough.getString(TaskerPluginContract.KEY_EVENT_ID))
        assertEquals("t1", passThrough.getBundle(TaskerPluginContract.KEY_EVENT_VARIABLES)!!.getString("%layla_taskid"))
        assertTrue(passThrough.containsKey(TaskerPluginContract.PASS_THROUGH_MESSAGE_ID))
        assertTrue(service.triggerEvent("nope", emptyMap()).isFailure)
    }

    @Test
    fun `inference_ready fires when the service starts with a model available`() = runBlocking {
        val withModel = TaskerPluginService(modelProvider = { Result.success(availableModel) }, context = app)
        withModel.initialize().getOrThrow()
        withModel.initialize().getOrThrow()
        val requests = broadcasts(TaskerPluginContract.ACTION_REQUEST_QUERY)
        assertEquals(1, requests.size)
        assertEquals(TaskerPluginService.EVENT_INFERENCE_READY,
            requests.single().getBundleExtra(TaskerPluginContract.EXTRA_PASS_THROUGH_DATA)!!.getString(TaskerPluginContract.KEY_EVENT_ID))

        service.initialize().getOrThrow() // no model: no event
        assertEquals(1, broadcasts(TaskerPluginContract.ACTION_REQUEST_QUERY).size)
    }

    @Test
    fun `query receiver matches the configured event and returns its variables`() {
        val request = TaskerPluginContract.requestQueryIntent(TaskerPluginService.EVENT_TASK_COMPLETE, mapOf("result" to "42"))
        val passThrough = request.getBundleExtra(TaskerPluginContract.EXTRA_PASS_THROUGH_DATA)
        fun query(eventId: String?, withPassThrough: Boolean) = Intent(TaskerPluginContract.ACTION_QUERY_CONDITION).apply {
            eventId?.let { putExtra(TaskerPluginContract.EXTRA_BUNDLE, TaskerPluginContract.eventBundle(it)) }
            if (withPassThrough) putExtra(TaskerPluginContract.EXTRA_PASS_THROUGH_DATA, passThrough)
        }

        val match = TaskerPluginContract.evaluateQuery(query(TaskerPluginService.EVENT_TASK_COMPLETE, true))
        assertEquals(TaskerPluginContract.RESULT_CONDITION_SATISFIED, match.resultCode)
        assertEquals("42", match.variables!!.getString("%layla_result"))
        assertEquals(TaskerPluginContract.RESULT_CONDITION_UNSATISFIED,
            TaskerPluginContract.evaluateQuery(query(TaskerPluginService.EVENT_INFERENCE_READY, true)).resultCode)
        assertEquals(TaskerPluginContract.RESULT_CONDITION_UNSATISFIED,
            TaskerPluginContract.evaluateQuery(query(TaskerPluginService.EVENT_TASK_COMPLETE, false)).resultCode)
        assertEquals(TaskerPluginContract.RESULT_CONDITION_UNKNOWN, TaskerPluginContract.evaluateQuery(query(null, true)).resultCode)

        // Through the real receiver as an ordered broadcast, as Tasker sends it
        var resultCode = 0
        var vars: Bundle? = null
        app.sendOrderedBroadcast(
            query(TaskerPluginService.EVENT_TASK_COMPLETE, true).setClass(app, TaskerQueryReceiver::class.java), null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    resultCode = getResultCode()
                    vars = getResultExtras(false)?.getBundle(TaskerPluginContract.EXTRA_VARIABLES_BUNDLE)
                }
            }, null, 0, null, null
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(TaskerPluginContract.RESULT_CONDITION_SATISFIED, resultCode)
        assertEquals("42", vars!!.getString("%layla_result"))
    }

    @Test
    fun `plugin components are declared in the manifest`() {
        val pm = app.packageManager
        fun receivers(action: String) = pm.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), 0).map { it.activityInfo.name }
        fun activities(action: String) = pm.queryIntentActivities(Intent(action).setPackage(app.packageName), 0).map { it.activityInfo.name }
        assertTrue(receivers(TaskerPluginContract.ACTION_FIRE_SETTING).contains(TaskerFireReceiver::class.java.name))
        assertTrue(receivers(TaskerPluginContract.ACTION_QUERY_CONDITION).contains(TaskerQueryReceiver::class.java.name))
        assertTrue(activities(TaskerPluginContract.ACTION_EDIT_SETTING).isNotEmpty())
        assertTrue(activities(TaskerPluginContract.ACTION_EDIT_CONDITION).contains(TaskerEventEditActivity::class.java.name))
    }
}
