package org.ninelym.layla.tasker.plugin

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Locale/Tasker plugin protocol (the public "Locale Developer Platform" plus Tasker's
 * `TaskerPlugin` extensions), and the bundles Layla stores in Tasker.
 *
 * Action plugin: Tasker opens [ACTION_EDIT_SETTING] (`TaskerActionEditActivity`), stores the
 * returned [EXTRA_BUNDLE] / [EXTRA_STRING_BLURB], and later sends [ACTION_FIRE_SETTING] with that
 * bundle to `TaskerFireReceiver`. When Tasker includes [EXTRA_PLUGIN_COMPLETION_INTENT] it waits for
 * [signalFinish], which returns `%layla_result` (or `%errmsg`) in [EXTRA_VARIABLES_BUNDLE].
 *
 * Event plugin: Tasker opens [ACTION_EDIT_CONDITION] (`TaskerEventEditActivity`); Layla broadcasts
 * [ACTION_REQUEST_QUERY] with [EXTRA_PASS_THROUGH_DATA] when an event fires, and Tasker then asks
 * `TaskerQueryReceiver` ([ACTION_QUERY_CONDITION]) whether each configured event matches.
 */
object TaskerPluginContract {
    private const val TAG = "TaskerPlugin"

    // Locale protocol
    /** Host opens the action edit activity. */
    const val ACTION_EDIT_SETTING = "com.twofortyfouram.locale.intent.action.EDIT_SETTING"
    /** Host fires a configured action. */
    const val ACTION_FIRE_SETTING = "com.twofortyfouram.locale.intent.action.FIRE_SETTING"
    /** Host opens the condition/event edit activity. */
    const val ACTION_EDIT_CONDITION = "com.twofortyfouram.locale.intent.action.EDIT_CONDITION"
    /** Host asks whether a condition/event is satisfied. */
    const val ACTION_QUERY_CONDITION = "com.twofortyfouram.locale.intent.action.QUERY_CONDITION"
    /** Plugin asks the host to re-query its conditions/events. */
    const val ACTION_REQUEST_QUERY = "com.twofortyfouram.locale.intent.action.REQUEST_QUERY"
    /** The plugin's stored configuration (primitive values only). */
    const val EXTRA_BUNDLE = "com.twofortyfouram.locale.intent.extra.BUNDLE"
    /** Short description of the configuration shown by the host. */
    const val EXTRA_STRING_BLURB = "com.twofortyfouram.locale.intent.extra.BLURB"
    /** Edit activity class name sent with [ACTION_REQUEST_QUERY]. */
    const val EXTRA_STRING_ACTIVITY_CLASS_NAME = "com.twofortyfouram.locale.intent.extra.ACTIVITY"
    /** Query result: condition satisfied. */
    const val RESULT_CONDITION_SATISFIED = 16
    /** Query result: condition not satisfied. */
    const val RESULT_CONDITION_UNSATISFIED = 17
    /** Query result: unknown. */
    const val RESULT_CONDITION_UNKNOWN = 18

    // Tasker extensions
    private const val TASKER_EXTRAS = "net.dinglisch.android.tasker.extras."
    /** Variables returned to Tasker (Bundle of "%name" to String). */
    const val EXTRA_VARIABLES_BUNDLE = TASKER_EXTRAS + "VARIABLES"
    /** Space-separated keys of [EXTRA_BUNDLE] in which Tasker replaces %variables before firing. */
    const val BUNDLE_KEY_VARIABLE_REPLACE_STRINGS = TASKER_EXTRAS + "VARIABLE_REPLACE_KEYS"
    /** How long (ms) Tasker should wait for [signalFinish]. */
    const val EXTRA_REQUESTED_TIMEOUT = TASKER_EXTRAS + "REQUESTED_TIMEOUT"
    /** Intent URI to broadcast when a synchronously-run action finishes. */
    const val EXTRA_PLUGIN_COMPLETION_INTENT = "net.dinglisch.android.extra.PLUGIN_COMPLETION_INTENT"
    /** Result code in the completion intent. */
    const val EXTRA_RESULT_CODE = TASKER_EXTRAS + "RESULT_CODE"
    /** Variables an action/event sets, for Tasker's variable picker ("%var\nLabel\nDescription"). */
    const val EXTRA_RELEVANT_VARIABLES = "net.dinglisch.android.tasker.RELEVANT_VARIABLES"
    /** Data passed from [ACTION_REQUEST_QUERY] through to [ACTION_QUERY_CONDITION]. */
    const val EXTRA_PASS_THROUGH_DATA = TASKER_EXTRAS + "PASS_THROUGH_DATA"
    /** Message id inside [EXTRA_PASS_THROUGH_DATA]. */
    const val PASS_THROUGH_MESSAGE_ID = "net.dinglisch.android.tasker.MESSAGE_ID"
    /** Action finished OK. */
    const val RESULT_CODE_OK = Activity.RESULT_OK
    /** Action failed (Tasker sets %err / %errmsg). */
    const val RESULT_CODE_FAILED = Activity.RESULT_FIRST_USER + 1

    // Layla's bundle keys
    private const val KEY_PREFIX = "org.ninelym.layla.tasker."
    /** Bundle: action id. */
    const val KEY_ACTION_ID = KEY_PREFIX + "ACTION_ID"
    /** Bundle: prefix of each action parameter. */
    const val KEY_PARAM_PREFIX = KEY_PREFIX + "PARAM."
    /** Bundle: event id. */
    const val KEY_EVENT_ID = KEY_PREFIX + "EVENT_ID"
    /** Bundle: format version. */
    const val KEY_VERSION = KEY_PREFIX + "VERSION"
    /** Pass-through: event variables. */
    const val KEY_EVENT_VARIABLES = KEY_PREFIX + "EVENT_VARIABLES"
    /** Current bundle format version. */
    const val BUNDLE_VERSION = 1

    /** Variable that receives an action's output. */
    const val VAR_RESULT = "%layla_result"
    /** Tasker's error message variable. */
    const val VAR_ERRMSG = "%errmsg"
    /** How long Tasker waits for an action (5 minutes: model replies can be slow). */
    const val ACTION_TIMEOUT_MS = 5 * 60 * 1000

    private val messageIds = AtomicInteger((System.nanoTime() and 0xffff).toInt())

    /** A configured action. */
    data class ActionConfig(val actionId: String, val parameters: Map<String, String>)

    /** Bundle for an action configuration (each parameter is its own key so Tasker can replace %vars in it). */
    fun actionBundle(config: ActionConfig): Bundle = Bundle().apply {
        putInt(KEY_VERSION, BUNDLE_VERSION)
        putString(KEY_ACTION_ID, config.actionId)
        config.parameters.forEach { (name, value) -> putString(KEY_PARAM_PREFIX + name, value) }
        putString(BUNDLE_KEY_VARIABLE_REPLACE_STRINGS, config.parameters.keys.joinToString(" ") { KEY_PARAM_PREFIX + it })
    }

    /** Reads an action configuration, or null when [bundle] isn't a valid Layla action bundle. */
    fun readAction(bundle: Bundle?): ActionConfig? {
        if (bundle == null) return null
        return try {
            val id = bundle.getString(KEY_ACTION_ID)?.takeIf { it.isNotBlank() } ?: return null
            if (bundle.getInt(KEY_VERSION, 0) !in 1..BUNDLE_VERSION) return null
            val params = bundle.keySet().filter { it.startsWith(KEY_PARAM_PREFIX) }
                .associate { it.removePrefix(KEY_PARAM_PREFIX) to bundle.getString(it).orEmpty() }
            ActionConfig(id, params)
        } catch (e: RuntimeException) {
            // A bundle from another app can fail to unparcel
            Log.w(TAG, "Unreadable plugin bundle", e)
            null
        }
    }

    /** Bundle for an event configuration. */
    fun eventBundle(eventId: String): Bundle = Bundle().apply {
        putInt(KEY_VERSION, BUNDLE_VERSION)
        putString(KEY_EVENT_ID, eventId)
    }

    /** Reads an event configuration's event id, or null. */
    fun readEventId(bundle: Bundle?): String? = try {
        bundle?.takeIf { it.getInt(KEY_VERSION, 0) in 1..BUNDLE_VERSION }?.getString(KEY_EVENT_ID)?.takeIf { it.isNotBlank() }
    } catch (e: RuntimeException) {
        Log.w(TAG, "Unreadable plugin bundle", e)
        null
    }

    /** Short description of an action configuration. */
    fun actionBlurb(actionName: String, parameters: Map<String, String>): String {
        val details = parameters.filterValues { it.isNotBlank() }.entries.joinToString(", ") { "${it.key}: ${it.value}" }
        return (if (details.isEmpty()) actionName else "$actionName - $details").take(120)
    }

    /**
     * The edit activity's result for an action: the bundle, the blurb, the variable it sets, and the
     * timeout asking Tasker to wait for the result.
     */
    fun actionEditResult(config: ActionConfig, actionName: String): Intent = Intent()
        .putExtra(EXTRA_BUNDLE, actionBundle(config))
        .putExtra(EXTRA_STRING_BLURB, actionBlurb(actionName, config.parameters))
        .putExtra(EXTRA_RELEVANT_VARIABLES, arrayOf("$VAR_RESULT\nLayla result\nThe output of the Layla action"))
        .putExtra(EXTRA_REQUESTED_TIMEOUT, ACTION_TIMEOUT_MS)

    /** The edit activity's result for an event. */
    fun eventEditResult(eventId: String, eventName: String, variableNames: List<String>): Intent = Intent()
        .putExtra(EXTRA_BUNDLE, eventBundle(eventId))
        .putExtra(EXTRA_STRING_BLURB, eventName)
        .putExtra(EXTRA_RELEVANT_VARIABLES, variableNames.map { "${taskerVariable(it)}\n$it\nFrom the Layla event" }.toTypedArray())

    /** Tasker local variable name for an event data key: `%layla_<key>`, lower case. */
    fun taskerVariable(key: String): String = "%layla_" + key.lowercase().replace(Regex("[^a-z0-9_]"), "_")

    /** The REQUEST_QUERY broadcast announcing event [eventId] with [data]. */
    fun requestQueryIntent(eventId: String, data: Map<String, String>): Intent {
        val passThrough = Bundle().apply {
            putString(KEY_EVENT_ID, eventId)
            putBundle(KEY_EVENT_VARIABLES, Bundle().apply { data.forEach { (k, v) -> putString(taskerVariable(k), v) } })
            putInt(PASS_THROUGH_MESSAGE_ID, messageIds.incrementAndGet())
        }
        return Intent(ACTION_REQUEST_QUERY)
            .putExtra(EXTRA_STRING_ACTIVITY_CLASS_NAME, TaskerEventEditActivity::class.java.name)
            .putExtra(EXTRA_PASS_THROUGH_DATA, passThrough)
    }

    /** Outcome of a QUERY_CONDITION. */
    data class QueryOutcome(val resultCode: Int, val variables: Bundle?)

    /**
     * Whether the event configured in [query]'s [EXTRA_BUNDLE] is the one announced in its
     * pass-through data; if so, the event's variables are returned with it.
     */
    fun evaluateQuery(query: Intent): QueryOutcome {
        val configured = readEventId(runCatching { query.getBundleExtra(EXTRA_BUNDLE) }.getOrNull())
            ?: return QueryOutcome(RESULT_CONDITION_UNKNOWN, null)
        val passThrough = runCatching { query.getBundleExtra(EXTRA_PASS_THROUGH_DATA) }.getOrNull()
            // Tasker polling without an event having fired
            ?: return QueryOutcome(RESULT_CONDITION_UNSATISFIED, null)
        val fired = passThrough.getString(KEY_EVENT_ID)
        return if (fired == configured) {
            QueryOutcome(RESULT_CONDITION_SATISFIED, passThrough.getBundle(KEY_EVENT_VARIABLES) ?: Bundle())
        } else {
            QueryOutcome(RESULT_CONDITION_UNSATISFIED, null)
        }
    }

    /**
     * Tell Tasker an action fired with [completionIntentUri] finished, returning [variables].
     */
    fun signalFinish(context: Context, completionIntentUri: String, resultCode: Int, variables: Bundle?) {
        val intent = Intent.parseUri(completionIntentUri, Intent.URI_INTENT_SCHEME)
            .putExtra(EXTRA_RESULT_CODE, resultCode)
        variables?.let { intent.putExtra(EXTRA_VARIABLES_BUNDLE, it) }
        context.sendBroadcast(intent)
    }
}
