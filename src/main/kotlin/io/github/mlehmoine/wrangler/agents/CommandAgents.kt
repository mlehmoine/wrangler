package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.application.PathManager
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
import io.github.mlehmoine.wrangler.agents.registry.AcpRegistry
import io.github.mlehmoine.wrangler.agents.registry.AgentInstaller
import io.github.mlehmoine.wrangler.agents.registry.Platform
import io.github.mlehmoine.wrangler.agents.registry.RegistryAgent
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** An ACP agent started from a command line. Subclasses say which command. */
abstract class CommandAgent : AgentAdapter {
    /** The command to run, preparing it first (e.g. downloading) if needed. Called off the EDT. */
    protected abstract fun command(progress: (String) -> Unit): AcpCommand

    override suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession = launch(spec, scope, null)
    override suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession = launch(spec, scope, sessionId)

    private suspend fun launch(spec: SessionSpec, scope: CoroutineScope, resumeId: String?): AgentSession {
        (availability() as? Availability.Unavailable)?.let { error(it.reason) }
        // Under an indicator that Stop (cancelling this coroutine) cancels, so a download in progress ends.
        val cmd = withContext(Dispatchers.IO) { com.intellij.openapi.progress.coroutineToIndicator { _ -> command(spec.progress) } }
        // Shell env first, then the agent's own env wins. Claude in Chrome follows Wrangler's setting for Claude
        // agents; others ignore the variable.
        // WRANGLER_CHAT: the observed-mode hooks in the worktree's Claude settings must ignore this session.
        val env = ClaudeCodeAdapter.shellEnv() + ClaudeCodeAdapter.chromeEnv(ClaudeCodeAdapter.chromeEnabled()) + (ClaudeHooks.CHAT_ENV to "1")
        return AcpSession.launch(cmd, spec.workingDir, env, scope, spec.clientFileOps, resumeId,
            agentId = id, agentName = displayName, signIn = spec.signIn, mcpServers = spec.mcpServers, replayHistory = spec.replayHistory)
    }

    companion object {
        /** [cmd] as an executable: an absolute path, or found on [path] (default: the login shell's PATH). */
        fun resolve(cmd: String, path: String? = null): Path? {
            val p = runCatching { Path.of(cmd) }.getOrNull() ?: return null
            if (p.isAbsolute) return p.takeIf { Files.isExecutable(it) }
            val dirs = path ?: ClaudeCodeAdapter.shellEnv()["PATH"] ?: System.getenv("PATH") ?: return null
            // On Windows a bare name means `.cmd`/`.exe`: Node ships an extensionless `npx` shell script beside `npx.cmd`
            // that Windows can't start.
            val names = if (!System.getProperty("os.name").startsWith("Windows")) listOf(cmd)
                else if (cmd.substringAfterLast('/').substringAfterLast('\\').contains('.')) listOf(cmd)
                else listOf("$cmd.cmd", "$cmd.exe")
            return dirs.split(File.pathSeparator).asSequence()
                .flatMap { dir -> names.asSequence().mapNotNull { runCatching { Path.of(dir, it) }.getOrNull() } }
                .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
        }
    }
}

/**
 * An agent added from the ACP Registry. Runs the version the registry currently lists: a binary is downloaded the
 * first time each version runs; npm and Python packages run through `npx` / `uvx`.
 */
class RegistryAgentAdapter(val registryId: String, private val registry: () -> RegistryAgent? = { AcpRegistry.getInstance().find(registryId) }) : CommandAgent() {
    override val id = ID_PREFIX + registryId
    override val displayName: String get() = registry()?.name ?: registryId

    override fun availability(): Availability {
        val agent = registry() ?: return Availability.Unavailable(
            "'$registryId' is not in the ACP Registry list Wrangler has. Check the network connection, or refresh the list in Settings → Tools → Wrangler → Agents.")
        return when (agent.kinds().firstOrNull { it == "binary" || runtime(it) != null }) {
            null -> Availability.Unavailable(when {
                agent.npx != null -> "${agent.name} runs with Node.js, but npx was not found on the shell PATH. Install Node.js 18 or later."
                agent.uvx != null -> "${agent.name} runs with uv, but uvx was not found on the shell PATH. Install uv (https://docs.astral.sh/uv/)."
                else -> "${agent.name} has no download for this platform (${Platform.current()})."
            })
            else -> Availability.Available
        }
    }

    override fun command(progress: (String) -> Unit): AcpCommand {
        val agent = registry() ?: error((availability() as Availability.Unavailable).reason)
        val binary = agent.binaries[Platform.current()]
        if (binary != null) {
            val exe = AgentInstaller(installRoot()).ensure(agent, binary, progress)
            return AcpCommand(exe.toString(), binary.args, binary.env)
        }
        agent.npx?.let { p -> runtime("npx")?.let { return AcpCommand(it.toString(), listOf("-y", p.pkg) + p.args, p.env) } }
        agent.uvx?.let { p -> runtime("uvx")?.let { return AcpCommand(it.toString(), listOf(p.pkg) + p.args, p.env) } }
        error((availability() as Availability.Unavailable).reason)
    }

    private fun runtime(kind: String): Path? = when (kind) {
        "npx" -> ClaudeCodeAdapter.npx()
        "uvx" -> resolve("uvx")
        else -> null
    }

    companion object {
        const val ID_PREFIX = "registry:"
        fun installRoot(): Path = Path.of(PathManager.getSystemPath(), "wrangler", "agents")
    }
}

/** An agent the user configured by command line in Settings. */
class CustomAgentAdapter(private val bean: WranglerSettings.CustomAgentBean) : CommandAgent() {
    override val id = ID_PREFIX + bean.name
    override val displayName = bean.name

    override fun availability(): Availability =
        if (exe() != null) Availability.Available
        else Availability.Unavailable("'${bean.name}': command not found: ${bean.command}. Check it in Settings → Tools → Wrangler → Agents.")

    override fun command(progress: (String) -> Unit): AcpCommand =
        AcpCommand((exe() ?: error((availability() as Availability.Unavailable).reason)).toString(), bean.args, bean.env)

    private fun exe() = resolve(bean.command, bean.env["PATH"])

    companion object {
        const val ID_PREFIX = "custom:"
    }
}
