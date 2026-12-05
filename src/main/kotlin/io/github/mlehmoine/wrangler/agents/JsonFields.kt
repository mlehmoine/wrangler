package io.github.mlehmoine.wrangler.agents

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Reading agent config and protocol JSON, where wrong-typed entries are skipped rather than fatal. */
object JsonFields {
    /** For hand-written files (acp.json) and the registry: trailing commas and comments allowed. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    val LENIENT = Json { allowTrailingComma = true; allowComments = true }

    /** A string, number or boolean at [key], as text; null when absent, null or not a primitive. */
    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /** `"key": ["a", "b"]`; non-primitive entries are skipped. */
    fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

    /** `"key": {"NAME": "value"}`, e.g. an `env` block; non-primitive values are skipped. */
    fun JsonObject.stringMap(key: String): Map<String, String> =
        (this[key] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap().orEmpty()
}
