package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import io.github.mlehmoine.wrangler.agents.JsonFields.stringList
import io.github.mlehmoine.wrangler.agents.JsonFields.stringMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import io.github.mlehmoine.wrangler.settings.WranglerSettings

/**
 * Agents the user already configured for JetBrains AI / Air in `~/.jetbrains/acp.json` (DESIGN §4.2.1,
 * agent discovery source 2). Format: `{"agent_servers": {"<name>": {"command": …, "args": […], "env": {…}}}}`;
 * other keys (e.g. `use_idea_mcp`) are ignored.
 */
object AcpJsonAgents {
    private val LOG = logger<AcpJsonAgents>()
    const val ID_PREFIX = "acp.json:"

    fun defaultFile(): Path = Path.of(System.getProperty("user.home"), ".jetbrains", "acp.json")

    /** The file's agents, read again only when it changes: the chat asks on the EDT, on every update. */
    fun load(file: Path = defaultFile()): List<AcpJsonAgent> {
        val stamp = runCatching { Files.getLastModifiedTime(file).toMillis() to Files.size(file) }.getOrNull() ?: return emptyList()
        cache?.let { (f, st, agents) -> if (f == file && st == stamp) return agents }
        val agents = runCatching { parse(Files.readString(file)) }.getOrElse {
            LOG.warn("Ignoring unreadable $file: ${it.message}"); emptyList()
        }
        cache = Triple(file, stamp, agents)
        return agents
    }

    @Volatile private var cache: Triple<Path, Pair<Long, Long>, List<AcpJsonAgent>>? = null

    fun parse(text: String): List<AcpJsonAgent> {
        val root = JsonFields.LENIENT.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val servers = root["agent_servers"] as? JsonObject ?: return emptyList()
        return servers.mapNotNull { (name, value) ->
            val o = value as? JsonObject ?: return@mapNotNull null
            val command = (o["command"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AcpJsonAgent(name, AcpCommand(command, o.stringList("args"), o.stringMap("env")))
        }
    }
}

/** An agent from acp.json, launched exactly as configured there. */
class AcpJsonAgent(val name: String, val command: AcpCommand) : CommandAgent() {
    override val id = AcpJsonAgents.ID_PREFIX + name
    override val displayName = "$name (acp.json)"

    override fun availability(): Availability =
        if (exe() != null) Availability.Available
        else Availability.Unavailable(WranglerBundle.message("acpJsonAgents.unavailable.notFound", name, command.command))

    override fun command(progress: (String) -> Unit): AcpCommand =
        command.copy(command = (exe() ?: error((availability() as Availability.Unavailable).reason)).toString())

    private fun exe() = resolve(command.command, command.env["PATH"])
}

/**
 * All agents: built-in adapters (extension point) first, then ACP Registry agents and custom agents added in
 * Settings, then acp.json entries.
 */
object AgentRegistry {
    fun all(): List<AgentAdapter> {
        val settings = WranglerSettings.getInstance().state
        return AgentAdapter.EP_NAME.extensionList +
            settings.registryAgents.map { RegistryAgentAdapter(it) } +
            settings.customAgents.filter { it.name.isNotBlank() }.map { CustomAgentAdapter(it.copy()) } +
            AcpJsonAgents.load()
    }

    /**
     * The agent with [id]; for no id (a task that never chose), the default one. An id that's gone (removed or renamed
     * in Settings) is null: quietly starting a different agent would be a surprise.
     */
    fun find(id: String?): AgentAdapter? = all().let { list -> if (id.isNullOrBlank()) list.firstOrNull() else list.firstOrNull { it.id == id } }
}
