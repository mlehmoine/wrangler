package io.github.mlehmoine.wrangler.agents

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.JsonFields.stringList
import io.github.mlehmoine.wrangler.agents.JsonFields.stringMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/** An MCP server handed to the agent in ACP's `session/new` (DESIGN §4.2.1 MCP passthrough). */
data class McpServer(
    val name: String,
    val transport: Transport,
    /** stdio: the command line and environment. */
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /** http and sse: where it listens, and headers to send. */
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
) {
    enum class Transport(val value: String) { STDIO("stdio"), HTTP("http"), SSE("sse") }

    /**
     * For the approval dialog: what will run, or where it connects, and what it's given (environment, headers). Meant
     * for a server parsed without expansion, so `${VAR}`s show which of your variables it would receive.
     */
    fun describe(): String {
        fun given(label: String, m: Map<String, String>) =
            if (m.isEmpty()) "" else " [$label: " + m.entries.joinToString(", ") { (k, v) -> "$k=$v" } + "]"
        return when (transport) {
            Transport.STDIO -> (listOf(command) + args).joinToString(" ") + given("env", env)
            else -> "$url (${transport.value})" + given("headers", headers)
        }
    }

    /** ACP's `McpServer`: stdio has no `type`; env and headers are lists of `{name, value}`. */
    fun toAcp(): JsonObject = buildJsonObject {
        fun pairs(m: Map<String, String>) = buildJsonArray { m.forEach { (k, v) -> add(buildJsonObject { put("name", k); put("value", v) }) } }
        put("name", name)
        when (transport) {
            Transport.STDIO -> {
                put("command", command)
                put("args", JsonArray(args.map(::JsonPrimitive)))
                put("env", pairs(env))
            }
            else -> {
                put("type", transport.value)
                put("url", url)
                put("headers", pairs(headers))
            }
        }
    }
}

/**
 * The repository's MCP servers, from `.mcp.json` at the root of the task's checkout: the file Claude Code, Cursor and
 * others read, `{"mcpServers": {"<name>": {"command", "args", "env"} | {"type": "http"|"sse", "url", "headers"}}}`.
 * `${VAR}` and `${VAR:-default}` in values are filled in from the environment, as Claude Code does.
 */
object McpConfig {
    const val FILE_NAME = ".mcp.json"

    fun file(dir: Path): Path? = dir.resolve(FILE_NAME).takeIf { Files.isRegularFile(it) }

    /** Throws when the file isn't valid JSON; entries it can't use are skipped. With [env] null, `${VAR}`s are kept as written. */
    fun parse(text: String, env: Map<String, String>?): List<McpServer> {
        val root = JsonFields.LENIENT.parseToJsonElement(text) as? JsonObject ?: error(WranglerBundle.message("mcpServers.error.notObject", FILE_NAME))
        val servers = root["mcpServers"] as? JsonObject ?: return emptyList()
        return servers.mapNotNull { (name, value) ->
            val o = value as? JsonObject ?: return@mapNotNull null
            fun str(key: String) = (o[key] as? JsonPrimitive)?.content?.let { expand(it, env) }
            fun map(key: String) = o.stringMap(key).mapValues { expand(it.value, env) }
            val type = str("type")?.lowercase()
            val url = str("url")
            when {
                type == "http" || type == "streamable-http" || (type == null && url != null && str("command") == null) ->
                    url?.let { McpServer(name, McpServer.Transport.HTTP, url = it, headers = map("headers")) }
                type == "sse" -> url?.let { McpServer(name, McpServer.Transport.SSE, url = it, headers = map("headers")) }
                type == null || type == "stdio" -> str("command")?.takeIf { it.isNotBlank() }?.let {
                    McpServer(name, McpServer.Transport.STDIO, command = it, args = o.stringList("args").map { a -> expand(a, env) }, env = map("env"))
                }
                else -> null
            }
        }
    }

    private val VAR = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}""")

    /** `${VAR}` → its value (empty if unset); `${VAR:-default}` → its value, or default when unset or empty. */
    fun expand(s: String, env: Map<String, String>?): String = if (env == null) s else VAR.replace(s) { m ->
        val value = env[m.groupValues[1]]
        if (m.groups[2] != null) value?.ifEmpty { null } ?: m.groupValues[2] else value.orEmpty()
    }

    /** Servers the agent can connect to: every agent takes stdio; http and sse only when it says so (`mcpCapabilities`). */
    fun supported(servers: List<McpServer>, agentCapabilities: JsonObject): Pair<List<McpServer>, List<McpServer>> {
        val caps = agentCapabilities["mcpCapabilities"] as? JsonObject
        fun can(key: String) = (caps?.get(key) as? JsonPrimitive)?.content == "true"
        return servers.partition {
            when (it.transport) {
                McpServer.Transport.STDIO -> true
                McpServer.Transport.HTTP -> can("http")
                McpServer.Transport.SSE -> can("sse")
            }
        }
    }
}
