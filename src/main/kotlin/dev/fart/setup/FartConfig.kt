package dev.fart.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path

/** Team config committed as `.fart.json` at the repo root (DESIGN §3.7, §7). */
data class FartConfig(
    val branchTemplate: String? = null,
    val baseBranch: String? = null,
    val setup: ScriptCommand? = null,
    val teardown: ScriptCommand? = null,
) {
    companion object {
        const val FILE_NAME = ".fart.json"
        val EMPTY = FartConfig()

        fun load(repoRoot: Path): FartConfig {
            val file = repoRoot.resolve(FILE_NAME)
            if (!Files.isRegularFile(file)) return EMPTY
            return parse(Files.readString(file))
        }

        /** Lenient: comments and trailing commas allowed; unknown keys ignored. Throws [FartConfigException] on bad shapes. */
        fun parse(text: String): FartConfig {
            val root = try {
                JSON.parseToJsonElement(text)
            } catch (e: Exception) {
                throw FartConfigException("${FILE_NAME} is not valid JSON: ${e.message}", e)
            }
            if (root !is JsonObject) throw FartConfigException("$FILE_NAME must contain a JSON object")
            val worktree = root["worktree"]
            if (worktree != null && worktree !is JsonObject && worktree !is JsonNull)
                throw FartConfigException("\"worktree\" must be an object")
            val wt = worktree as? JsonObject
            return FartConfig(
                branchTemplate = root.string("branchTemplate"),
                baseBranch = root.string("baseBranch"),
                setup = wt?.get("setup")?.let { ScriptCommand.from(it, "worktree.setup") },
                teardown = wt?.get("teardown")?.let { ScriptCommand.from(it, "worktree.teardown") },
            )
        }

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        private val JSON = Json { allowComments = true; allowTrailingComma = true; isLenient = false }

        private fun JsonObject.string(key: String): String? = when (val v = this[key]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (v.isString) v.content.takeIf { it.isNotBlank() } else throw FartConfigException("\"$key\" must be a string")
            else -> throw FartConfigException("\"$key\" must be a string")
        }
    }
}

/** A path to an executable, or an argv array. Run directly, never through a shell. */
data class ScriptCommand(val argv: List<String>) {
    init { require(argv.isNotEmpty()) }

    companion object {
        fun from(element: JsonElement, field: String): ScriptCommand? = when (element) {
            JsonNull -> null
            is JsonPrimitive -> {
                val s = element.contentOrNull?.takeIf { element.isString && it.isNotBlank() }
                    ?: throw FartConfigException("\"$field\" must be a non-empty string or array of strings")
                ScriptCommand(listOf(s))
            }
            is JsonArray -> {
                val argv = element.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?: throw FartConfigException("\"$field\" array must contain only strings") }
                if (argv.isEmpty() || argv[0].isBlank()) throw FartConfigException("\"$field\" array must not be empty")
                ScriptCommand(argv)
            }
            else -> throw FartConfigException("\"$field\" must be a string or array of strings")
        }
    }
}

class FartConfigException(message: String, cause: Throwable? = null) : Exception(message, cause)
