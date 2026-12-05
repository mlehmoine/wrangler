package io.github.mlehmoine.wrangler.agents.claude

import com.intellij.util.EnvironmentUtil
import io.github.mlehmoine.wrangler.agents.AgentAdapter
import io.github.mlehmoine.wrangler.agents.AgentSession
import io.github.mlehmoine.wrangler.agents.Availability
import io.github.mlehmoine.wrangler.agents.SessionSpec
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Claude Code over ACP via the `claude-agent-acp` adapter (DESIGN §4.2.1). Uses the user's existing
 * Claude Code login; Wrangler stores no credentials.
 */
class ClaudeCodeAdapter : AgentAdapter {
    override val id = ID
    override val displayName = "Claude Code"

    override fun availability(): Availability =
        if (npx() != null) Availability.Available
        else Availability.Unavailable("Node.js (npx) was not found on your shell PATH. Install Node 18+ to run Claude Code over ACP.")

    override suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession = launch(spec, scope, null)

    override suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession = launch(spec, scope, sessionId)

    private suspend fun launch(spec: SessionSpec, scope: CoroutineScope, resumeId: String?): AgentSession {
        val npx = npx() ?: error((availability() as Availability.Unavailable).reason)
        val cmd = AcpCommand(npx.toString(), listOf("-y", PACKAGE))
        val env = shellEnv() + chromeEnv(chromeEnabled())
        return AcpSession.launch(cmd, spec.workingDir, env, scope, spec.clientFileOps, resumeId, agentId = id)
    }

    companion object {
        const val ID = "claude-code"
        /** Pinned: the version Wrangler's fixtures were recorded against (src/test/resources/acp). */
        const val PACKAGE = "@agentclientprotocol/claude-agent-acp@0.107.0"

        /**
         * Under the SDK, which the ACP adapter runs Claude Code through, Claude Code ignores its own "Claude in
         * Chrome: Enabled by default" setting; Chrome is connected only with `--chrome` or `CLAUDE_CODE_ENABLE_CFC=1`.
         * So Wrangler decides, from its setting, and says so explicitly either way.
         */
        fun chromeEnv(enabled: Boolean): Map<String, String> = mapOf("CLAUDE_CODE_ENABLE_CFC" to if (enabled) "1" else "0")

        fun chromeEnabled(
            choice: io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice = io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().state.chrome,
            env: Map<String, String> = shellEnv(),
        ): Boolean = when (choice) {
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.ON -> true
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.OFF -> false
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.FOLLOW_CLAUDE_CODE -> claudeChromeDefault(globalConfig(env))
        }

        /** Claude Code's global config: `$CLAUDE_CONFIG_DIR/.claude.json`, else `~/.claude.json`. */
        fun globalConfig(env: Map<String, String>): Path =
            env["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it, ".claude.json") }
                ?: Path.of(System.getProperty("user.home"), ".claude.json")

        /** `claudeInChromeDefaultEnabled` from that config; false when it's missing or unreadable. */
        fun claudeChromeDefault(config: Path): Boolean = runCatching {
            val json = kotlinx.serialization.json.Json.parseToJsonElement(Files.readString(config))
            ((json as kotlinx.serialization.json.JsonObject)["claudeInChromeDefaultEnabled"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content == "true"
        }.getOrDefault(false)

        /** The login-shell environment, so nvm/asdf/homebrew PATH entries work in a Dock-launched IDE. */
        fun shellEnv(): Map<String, String> = EnvironmentUtil.getEnvironmentMap()

        fun npx(): Path? {
            val path = shellEnv()["PATH"] ?: System.getenv("PATH") ?: return null
            val names = if (System.getProperty("os.name").startsWith("Windows")) listOf("npx.cmd", "npx.exe") else listOf("npx")
            return path.split(File.pathSeparator).asSequence()
                .flatMap { dir -> names.asSequence().map { Path.of(dir, it) } }
                .firstOrNull { Files.isExecutable(it) }
        }
    }
}
