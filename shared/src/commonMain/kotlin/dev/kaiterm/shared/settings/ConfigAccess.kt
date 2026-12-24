package dev.kaiterm.shared.settings

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.doubleOrNull

/** Small typed readers over the settings JSON, so no app re-implements them (or invents its own defaults). */
fun JsonObject.text(key: String, default: String = ""): String = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content ?: default
fun JsonObject.bool(key: String, default: Boolean = false): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: default
fun JsonObject.int(key: String, default: Int = 0): Int = this[key].wholeNumber() ?: default

/** A whole number written as 22 or as 22.0: the desktop's editors store numbers as JSON doubles, so every app must read both. */
fun JsonElement?.wholeNumber(): Int? {
    val primitive = (this as? JsonPrimitive)?.takeUnless { it is JsonNull } ?: return null
    return primitive.intOrNull ?: primitive.doubleOrNull?.takeIf { it == it.toInt().toDouble() }?.toInt()
}
fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

/** Seconds between connections and between commands (`connection_stagger`, 0.1 increments), as milliseconds. */
fun JsonObject.staggerMillis(): Long {
    val seconds = (this["connection_stagger"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
    return (seconds.coerceAtLeast(0.0) * 1000).toLong()
}

internal fun JsonElement?.primitiveText(): String = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content.orEmpty()
