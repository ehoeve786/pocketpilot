package app.pocketpilot.core.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// Tool argument readers: null when the argument is missing, JSON null, not a primitive or not of the type.

fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

/** Fails with [ToolErrorCode.INVALID_ARGUMENTS] for a whole number too big for an Int, which the schema check lets through. */
fun JsonObject.int(name: String): Int? {
    val value = this[name] as? JsonPrimitive ?: return null
    value.intOrNull?.let { return it }
    if (value.longOrNull != null) throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, "Argument '$name' is out of range")
    return null
}

fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

fun JsonObject.boolean(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull
