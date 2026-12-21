package org.ninelym.layla.tasker

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * Thrown when a workflow contains something that can't be stored, such as a
 * [WorkflowAction.Custom] or [WorkflowCondition.Custom] lambda.
 */
class WorkflowNotPersistableException(message: String) : IllegalArgumentException(message)

/**
 * JSON encoding of workflow steps. Values in [WorkflowAction.SetVariable] and
 * [WorkflowCondition.VariableEquals] keep their type (String, Int, Long, Double, Boolean).
 */
object WorkflowCodec {

    private val json = Json

    /** Whether every step of [steps] can be encoded. */
    fun isPersistable(steps: List<WorkflowStep>): Boolean = runCatching { encodeSteps(steps) }.isSuccess

    /** Encode [steps]; throws [WorkflowNotPersistableException] for lambdas or unsupported values. */
    fun encodeSteps(steps: List<WorkflowStep>): String = JsonArray(steps.map { step ->
        buildJsonObject {
            put("id", step.id)
            put("name", step.name)
            put("action", encodeAction(step))
            put("condition", step.condition?.let { encodeCondition(step, it) } ?: JsonNull)
            put("nextStep", step.nextStep)
            put("elseBranch", step.elseBranch)
        }
    }).toString()

    /** Decode what [encodeSteps] produced. */
    fun decodeSteps(text: String): List<WorkflowStep> = json.parseToJsonElement(text).jsonArray.map { element ->
        val o = element.jsonObject
        WorkflowStep(
            id = o.string("id"),
            name = o.string("name"),
            action = decodeAction(o.getValue("action").jsonObject),
            condition = (o["condition"] as? JsonObject)?.let { decodeCondition(it) },
            nextStep = (o["nextStep"] as? JsonPrimitive)?.intOrNull,
            elseBranch = (o["elseBranch"] as? JsonPrimitive)?.intOrNull
        )
    }

    private fun encodeAction(step: WorkflowStep): JsonObject = when (val a = step.action) {
        is WorkflowAction.AIInference -> buildJsonObject { put("type", "ai"); put("prompt", a.prompt) }
        is WorkflowAction.SendNotification -> buildJsonObject { put("type", "notify"); put("message", a.message) }
        is WorkflowAction.Delay -> buildJsonObject { put("type", "delay"); put("ms", a.milliseconds) }
        is WorkflowAction.SetVariable -> buildJsonObject {
            put("type", "set"); put("name", a.name); put("value", encodeValue(a.value, step.id))
        }
        is WorkflowAction.Custom -> throw WorkflowNotPersistableException("Step '${step.id}' runs custom code, which can't be stored")
    }

    private fun decodeAction(o: JsonObject): WorkflowAction = when (val type = o.string("type")) {
        "ai" -> WorkflowAction.AIInference(o.string("prompt"))
        "notify" -> WorkflowAction.SendNotification(o.string("message"))
        "delay" -> WorkflowAction.Delay(o.getValue("ms").jsonPrimitive.long)
        "set" -> WorkflowAction.SetVariable(o.string("name"), decodeValue(o.getValue("value").jsonObject))
        else -> throw IllegalArgumentException("Unknown workflow action type: $type")
    }

    private fun encodeCondition(step: WorkflowStep, c: WorkflowCondition): JsonObject = when (c) {
        is WorkflowCondition.VariableEquals -> buildJsonObject {
            put("type", "equals"); put("variable", c.variable); put("value", encodeValue(c.expectedValue, step.id))
        }
        is WorkflowCondition.VariableContains -> buildJsonObject {
            put("type", "contains"); put("variable", c.variable); put("substring", c.substring)
        }
        is WorkflowCondition.AIDecision -> buildJsonObject { put("type", "ai"); put("prompt", c.prompt) }
        is WorkflowCondition.TimeBasedCondition -> buildJsonObject {
            put("type", "time"); put("start", c.startHour); put("end", c.endHour)
        }
        is WorkflowCondition.Custom -> throw WorkflowNotPersistableException("Step '${step.id}' has a custom condition, which can't be stored")
    }

    private fun decodeCondition(o: JsonObject): WorkflowCondition = when (val type = o.string("type")) {
        "equals" -> WorkflowCondition.VariableEquals(o.string("variable"), decodeValue(o.getValue("value").jsonObject))
        "contains" -> WorkflowCondition.VariableContains(o.string("variable"), o.string("substring"))
        "ai" -> WorkflowCondition.AIDecision(o.string("prompt"))
        "time" -> WorkflowCondition.TimeBasedCondition(o.getValue("start").jsonPrimitive.int, o.getValue("end").jsonPrimitive.int)
        else -> throw IllegalArgumentException("Unknown workflow condition type: $type")
    }

    private fun encodeValue(value: Any, stepId: String): JsonObject = when (value) {
        is String -> buildJsonObject { put("t", "s"); put("v", value) }
        is Int -> buildJsonObject { put("t", "i"); put("v", value) }
        is Long -> buildJsonObject { put("t", "l"); put("v", value) }
        is Double -> buildJsonObject { put("t", "d"); put("v", value) }
        is Boolean -> buildJsonObject { put("t", "b"); put("v", value) }
        else -> throw WorkflowNotPersistableException(
            "Step '$stepId' uses a ${value::class.simpleName} value; only String, Int, Long, Double and Boolean can be stored"
        )
    }

    private fun decodeValue(o: JsonObject): Any {
        val v = o.getValue("v").jsonPrimitive
        return when (val t = o.string("t")) {
            "s" -> v.content
            "i" -> v.int
            "l" -> v.long
            "d" -> v.double
            "b" -> v.boolean
            else -> throw IllegalArgumentException("Unknown value type: $t")
        }
    }

    private fun JsonObject.string(key: String): String =
        (this[key] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("Missing '$key'")
}
