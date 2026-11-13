package dev.fart.agents.claude

import com.intellij.util.EnvironmentUtil
import dev.fart.agents.AgentAdapter
import dev.fart.agents.AgentSession
import dev.fart.agents.Availability
import dev.fart.agents.SessionSpec
import dev.fart.agents.acp.AcpCommand
import dev.fart.agents.acp.AcpSession
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Claude Code over ACP via the `claude-agent-acp` adapter (DESIGN §4.2.1). Uses the user's existing
 * Claude Code login; Fart stores no credentials.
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
        return AcpSession.launch(cmd, spec.workingDir, shellEnv(), scope, spec.clientFileOps, resumeId, agentId = id)
    }

    companion object {
        const val ID = "claude-code"
        /** Pinned: the version Fart's fixtures were recorded against (src/test/resources/acp). */
        const val PACKAGE = "@agentclientprotocol/claude-agent-acp@0.107.0"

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
