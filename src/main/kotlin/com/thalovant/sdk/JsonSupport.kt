package com.thalovant.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val ThalovantJson: Json = Json {
    ignoreUnknownKeys = true
}

internal val EMPTY_JSON_OBJECT: JsonObject = JsonObject(emptyMap())

internal fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

/** Returns the first element present under any of [keys], even if it is JsonNull. */
internal fun JsonObject.firstElement(vararg keys: String): JsonElement? {
    for (key in keys) {
        if (containsKey(key)) {
            return this[key]
        }
    }
    return null
}

/** Mirrors the Node SDK `optional(value)`: string content of a primitive, trimmed, empty coerced to null. */
internal fun optionalString(element: JsonElement?): String? {
    if (element == null || element is JsonNull) {
        return null
    }
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.content.trim().ifEmpty { null }
}

internal fun JsonObject.optionalString(vararg keys: String): String? = optionalString(firstElement(*keys))

/** Mirrors the Node SDK `enabledValue(value, fallback)` for protocol flags. */
internal fun enabledValue(element: JsonElement?, fallback: Boolean): Boolean {
    when (element) {
        null, is JsonNull -> return fallback
        is JsonPrimitive -> {
            when (element.content.trim().lowercase()) {
                "1", "true", "yes", "on" -> return true
                "0", "false", "no", "off" -> return false
            }
            return fallback
        }
        is JsonObject -> return enabledValue(element["enabled"], fallback)
        else -> return fallback
    }
}

/** An identity's port, under the first of its spellings that holds one: a blank one hides no other. 5679 without any. */
internal fun portOf(input: JsonObject): Int {
    for (name in listOf("default_port", "defaultPort", "port", "hub_http_port")) {
        val value = input[name] ?: continue
        val text = (value as? JsonPrimitive)?.let { if (it is JsonNull) "" else it.content.trim() } ?: value.toString()
        if (text.isEmpty()) continue
        val port = text.toIntOrNull()
            ?: (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()?.let { number -> number.toInt().takeIf { it.toDouble() == number } }
            ?: throw ThalovantIdentityException("Identity field must be an integer: $name")
        return if (port > 0) port else 5679
    }
    return 5679
}

/** Truthiness check used by the HiveMind handshake, mirroring JS truthiness for JSON values. */
internal fun truthy(element: JsonElement?): Boolean = when (element) {
    null, is JsonNull -> false
    is JsonPrimitive -> element.content.isNotEmpty() && element.content != "false" && element.content != "0"
    else -> true
}
