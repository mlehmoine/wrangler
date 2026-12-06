package io.github.mlehmoine.wrangler.setup

import kotlinx.serialization.json.Json
import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path

/** Team config committed as `.wrangler.json` at the repo root (DESIGN §3.7, §7). */
data class WranglerConfig(
    val branchTemplate: String? = null,
    val baseBranch: String? = null,
    val setup: ScriptCommand? = null,
    val teardown: ScriptCommand? = null,
    /** Read from [LEGACY_FILE_NAME]: scripts then also get the old `FART_*` variables. */
    val legacy: Boolean = false,
) {
    /** The file this was read from (or would be). */
    val fileName: String get() = if (legacy) LEGACY_FILE_NAME else FILE_NAME

    companion object {
        const val FILE_NAME = ".wrangler.json"
        /** The name before the plugin was renamed from Fart; read when [FILE_NAME] is absent. */
        const val LEGACY_FILE_NAME = ".fart.json"
        val EMPTY = WranglerConfig()

        /** The config file in [repoRoot]: `.wrangler.json`, else `.fart.json`, else null. */
        fun file(repoRoot: Path): Path? =
            listOf(FILE_NAME, LEGACY_FILE_NAME).map(repoRoot::resolve).firstOrNull(Files::isRegularFile)

        fun load(repoRoot: Path): WranglerConfig {
            val file = file(repoRoot) ?: return EMPTY
            val legacy = file.fileName.toString() == LEGACY_FILE_NAME
            return parse(Files.readString(file), file.fileName.toString()).copy(legacy = legacy)
        }

        /** Lenient: comments and trailing commas allowed; unknown keys ignored. Throws [WranglerConfigException] on bad shapes. */
        fun parse(text: String, name: String = FILE_NAME): WranglerConfig {
            val root = try {
                JSON.parseToJsonElement(text)
            } catch (e: Exception) {
                throw WranglerConfigException(WranglerBundle.message("wranglerConfig.invalidJson", name, e.message.toString()), e)
            }
            if (root !is JsonObject) throw WranglerConfigException(WranglerBundle.message("wranglerConfig.notObject", name))
            val worktree = root["worktree"]
            if (worktree != null && worktree !is JsonObject && worktree !is JsonNull)
                throw WranglerConfigException(WranglerBundle.message("wranglerConfig.worktreeNotObject"))
            val wt = worktree as? JsonObject
            return WranglerConfig(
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
            is JsonPrimitive -> if (v.isString) v.content.takeIf { it.isNotBlank() } else throw WranglerConfigException(WranglerBundle.message("wranglerConfig.notString", key))
            else -> throw WranglerConfigException(WranglerBundle.message("wranglerConfig.notString", key))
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
                    ?: throw WranglerConfigException(WranglerBundle.message("wranglerConfig.command.notNonEmpty", field))
                ScriptCommand(listOf(s))
            }
            is JsonArray -> {
                val argv = element.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?: throw WranglerConfigException(WranglerBundle.message("wranglerConfig.command.onlyStrings", field)) }
                if (argv.isEmpty() || argv[0].isBlank()) throw WranglerConfigException(WranglerBundle.message("wranglerConfig.command.empty", field))
                ScriptCommand(argv)
            }
            else -> throw WranglerConfigException(WranglerBundle.message("wranglerConfig.command.wrongType", field))
        }
    }
}

class WranglerConfigException(message: String, cause: Throwable? = null) : Exception(message, cause)
