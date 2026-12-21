package org.ninecog.cognitive.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Converts between kotlinx.serialization JSON trees and the plain Kotlin values (maps, lists,
 * strings, numbers, booleans) that the mesh API and the embodiment bindings take as payloads.
 */
internal object JsonPlain {
    /** JSON settings shared by the mesh server and its clients in this module. */
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /**
     * [element] as plain values: objects become maps (null members dropped, since payload maps hold
     * non-null values), arrays lists, integral numbers Long, other numbers Double; JSON null is null.
     */
    fun toPlain(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonObject -> toMap(element)
        is JsonArray -> element.map { toPlain(it) }
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.booleanOrNull
            element.longOrNull != null -> element.longOrNull
            else -> element.doubleOrNull ?: element.content
        }
    }

    /** [obj] as a map with its null members dropped. */
    fun toMap(obj: JsonObject): Map<String, Any> =
        obj.entries.mapNotNull { (k, v) -> toPlain(v)?.let { k to it } }.toMap()

    /**
     * [value] as JSON: maps, collections, arrays, numbers, strings, booleans and enums map directly;
     * any other object is written as its `toString()`.
     */
    fun fromPlain(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Enum<*> -> JsonPrimitive(value.name)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to fromPlain(v) })
        is Iterable<*> -> JsonArray(value.map { fromPlain(it) })
        is Array<*> -> JsonArray(value.map { fromPlain(it) })
        is FloatArray -> JsonArray(value.map { JsonPrimitive(it) })
        is DoubleArray -> JsonArray(value.map { JsonPrimitive(it) })
        is IntArray -> JsonArray(value.map { JsonPrimitive(it) })
        is LongArray -> JsonArray(value.map { JsonPrimitive(it) })
        else -> JsonPrimitive(value.toString())
    }
}
