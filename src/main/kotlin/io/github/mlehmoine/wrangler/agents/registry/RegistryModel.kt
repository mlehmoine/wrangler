package io.github.mlehmoine.wrangler.agents.registry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One agent in the ACP Registry (https://agentclientprotocol.com/registry), as listed in its `registry.json`.
 * An agent ships as an npm package (run with `npx`), a Python package (run with `uvx`), and/or per-platform
 * archives with an executable inside.
 */
data class RegistryAgent(
    val id: String,
    val name: String,
    val version: String,
    val description: String? = null,
    val website: String? = null,
    val npx: Package? = null,
    val uvx: Package? = null,
    /** Keyed by platform, e.g. `darwin-aarch64` (see [Platform]). */
    val binaries: Map<String, Binary> = emptyMap(),
) {
    data class Package(val pkg: String, val args: List<String> = emptyList(), val env: Map<String, String> = emptyMap())
    data class Binary(val archive: String, val cmd: String, val args: List<String> = emptyList(), val env: Map<String, String> = emptyMap(), val sha256: String? = null)

    /** How this agent can run here, in order of preference: a binary needs no runtime, then npx, then uvx. */
    fun kinds(platform: String = Platform.current()): List<String> = listOfNotNull(
        "binary".takeIf { platform in binaries }, "npx".takeIf { npx != null }, "uvx".takeIf { uvx != null },
    )
}

object RegistryParser {
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val JSON = Json { allowTrailingComma = true; allowComments = true }

    /** Lenient: entries without an id, name, version or a usable distribution are skipped. */
    fun parse(text: String): List<RegistryAgent> {
        val root = JSON.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val agents = root["agents"] as? JsonArray ?: return emptyList()
        return agents.mapNotNull { (it as? JsonObject)?.let(::agent) }
    }

    private fun agent(o: JsonObject): RegistryAgent? {
        val id = o.str("id") ?: return null
        val dist = o["distribution"] as? JsonObject ?: return null
        val binaries = (dist["binary"] as? JsonObject)?.mapNotNull { (platform, v) ->
            val b = v as? JsonObject ?: return@mapNotNull null
            val archive = b.str("archive") ?: return@mapNotNull null
            val cmd = b.str("cmd") ?: return@mapNotNull null
            platform to RegistryAgent.Binary(archive, cmd, b.strings("args"), b.env(), b.str("sha256"))
        }?.toMap().orEmpty()
        val agent = RegistryAgent(
            id = id,
            name = o.str("name") ?: id,
            version = o.str("version") ?: return null,
            description = o.str("description"),
            website = o.str("website") ?: o.str("repository"),
            npx = (dist["npx"] as? JsonObject)?.pkg(),
            uvx = (dist["uvx"] as? JsonObject)?.pkg(),
            binaries = binaries,
        )
        return agent.takeIf { it.npx != null || it.uvx != null || it.binaries.isNotEmpty() }
    }

    private fun JsonObject.pkg() = str("package")?.let { RegistryAgent.Package(it, strings("args"), env()) }
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    private fun JsonObject.strings(key: String) = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
    private fun JsonObject.env() = (this["env"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap().orEmpty()
}

/** The registry's platform keys: `darwin|linux|windows` + `-aarch64|-x86_64`. */
object Platform {
    fun current(os: String = System.getProperty("os.name"), arch: String = System.getProperty("os.arch")): String {
        val o = when {
            os.startsWith("Mac", ignoreCase = true) || os.startsWith("Darwin", ignoreCase = true) -> "darwin"
            os.startsWith("Windows", ignoreCase = true) -> "windows"
            else -> "linux"
        }
        val a = when (arch.lowercase()) {
            "aarch64", "arm64" -> "aarch64"
            else -> "x86_64"
        }
        return "$o-$a"
    }
}
