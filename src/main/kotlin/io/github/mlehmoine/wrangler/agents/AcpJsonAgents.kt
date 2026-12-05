package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Agents the user already configured for JetBrains AI / Air in `~/.jetbrains/acp.json` (DESIGN §4.2.1,
 * agent discovery source 2). Format: `{"agent_servers": {"<name>": {"command": …, "args": […], "env": {…}}}}`;
 * other keys (e.g. `use_idea_mcp`) are ignored.
 */
object AcpJsonAgents {
    private val LOG = logger<AcpJsonAgents>()
    const val ID_PREFIX = "acp.json:"

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val JSON = Json { allowTrailingComma = true; allowComments = true }

    fun defaultFile(): Path = Path.of(System.getProperty("user.home"), ".jetbrains", "acp.json")

    fun load(file: Path = defaultFile()): List<AcpJsonAgent> {
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching { parse(Files.readString(file)) }.getOrElse {
            LOG.warn("Ignoring unreadable $file: ${it.message}"); emptyList()
        }
    }

    fun parse(text: String): List<AcpJsonAgent> {
        val root = JSON.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val servers = root["agent_servers"] as? JsonObject ?: return emptyList()
        return servers.mapNotNull { (name, value) ->
            val o = value as? JsonObject ?: return@mapNotNull null
            val command = (o["command"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val args = (o["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            val env = (o["env"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap().orEmpty()
            AcpJsonAgent(name, AcpCommand(command, args, env))
        }
    }
}

/** An agent from acp.json, launched exactly as configured there. */
class AcpJsonAgent(val name: String, val command: AcpCommand) : AgentAdapter {
    override val id = AcpJsonAgents.ID_PREFIX + name
    override val displayName = "$name (acp.json)"

    override fun availability(): Availability =
        if (resolve(command.command) != null) Availability.Available
        else Availability.Unavailable("“$name” in ~/.jetbrains/acp.json: command not found: ${command.command}")

    override suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession = launch(spec, scope, null)
    override suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession = launch(spec, scope, sessionId)

    private suspend fun launch(spec: SessionSpec, scope: CoroutineScope, resumeId: String?): AgentSession {
        val exe = resolve(command.command) ?: error((availability() as Availability.Unavailable).reason)
        // Shell env first, then the entry's own env (e.g. its PATH) wins, as JetBrains AI does. Claude in Chrome
        // follows Wrangler's setting for Claude entries; other agents ignore the variable, and an entry can override it.
        val env = ClaudeCodeAdapter.shellEnv() + ClaudeCodeAdapter.chromeEnv(ClaudeCodeAdapter.chromeEnabled())
        return AcpSession.launch(command.copy(command = exe.toString()), spec.workingDir, env, scope,
            spec.clientFileOps, resumeId, agentId = id)
    }

    private fun resolve(cmd: String): Path? {
        val p = Path.of(cmd)
        if (p.isAbsolute) return p.takeIf { Files.isExecutable(it) }
        val path = command.env["PATH"] ?: ClaudeCodeAdapter.shellEnv()["PATH"] ?: return null
        return path.split(File.pathSeparator).map { Path.of(it, cmd) }.firstOrNull { Files.isExecutable(it) }
    }
}

/** All agents: built-in adapters (extension point) first, then acp.json entries. */
object AgentRegistry {
    fun all(): List<AgentAdapter> = AgentAdapter.EP_NAME.extensionList + AcpJsonAgents.load()

    /** The agent with [id], else the built-in default (Claude Code). */
    fun find(id: String?): AgentAdapter? = all().let { list -> list.firstOrNull { it.id == id } ?: list.firstOrNull() }
}
