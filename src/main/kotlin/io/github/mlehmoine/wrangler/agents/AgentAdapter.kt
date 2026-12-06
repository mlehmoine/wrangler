package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.extensions.ExtensionPointName
import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/** Agent adapter SPI (DESIGN §4.1): Claude Code built in, plus ACP Registry, custom and acp.json agents (AgentRegistry). */
interface AgentAdapter {
    val id: String
    val displayName: String
    fun availability(): Availability
    /** Reads the repository's `.mcp.json` itself (Claude Code), so Wrangler doesn't pass those servers again. */
    val readsMcpJson: Boolean get() = false
    /** Starts a new session with cwd = [spec].workingDir. */
    suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession
    /** Reattaches to an earlier session (e.g. after an IDE restart). */
    suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession

    companion object {
        val EP_NAME: ExtensionPointName<AgentAdapter> = ExtensionPointName.create("io.github.mlehmoine.wrangler.agentAdapter")
    }
}

sealed interface Availability {
    data object Available : Availability
    data class Unavailable(val reason: String) : Availability
}

data class SessionSpec(
    val workingDir: Path,
    /** Main-checkout tasks route file reads/writes through IDE documents (DESIGN §3.8). */
    val clientFileOps: ClientFileOps? = null,
    /** Progress before the session exists, such as downloading the agent. */
    val progress: (String) -> Unit = {},
    /** Asked when the agent says the user must sign in first; null = report the error. */
    val signIn: (suspend (SignInRequest) -> AuthMethod?)? = null,
    /** Offered to the agent in `session/new` (DESIGN §4.2.1 MCP passthrough). */
    val mcpServers: List<McpServer> = emptyList(),
    /** On resume, show the session's history as the agent replays it (a session taken over from the terminal). */
    val replayHistory: Boolean = false,
)

/** A way to sign in that an agent offers (ACP `authMethods`). */
data class AuthMethod(
    val id: String,
    val name: String,
    val description: String? = null,
    /** `agent` (the agent signs in itself, e.g. in a browser), `terminal` (run the agent in a terminal) or `env_var`. */
    val type: String = "agent",
    /** For `terminal`: arguments for the agent's own command, and extra environment. */
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /** For `env_var`: the variables to set. */
    val vars: List<String> = emptyList(),
)

/**
 * The agent needs a sign-in: its methods, and how it was launched ([command], [env]), for a `terminal` sign-in to run
 * with the method's extra arguments.
 */
data class SignInRequest(val agentName: String, val methods: List<AuthMethod>, val command: List<String>, val env: Map<String, String> = emptyMap())

/** The user chose not to sign in, or must finish elsewhere (a terminal, an environment variable) and try again. */
class SignInNeeded(message: String) : Exception(message)

/** Client-side file operations offered to the agent (ACP `fs/read_text_file`, `fs/write_text_file`). */
interface ClientFileOps {
    suspend fun read(path: Path, line: Int?, limit: Int?): String
    suspend fun write(path: Path, content: String)
}

interface AgentSession {
    val sessionId: String
    /** The agent's process, when it has one: what it starts doesn't count as an agent in the terminal. */
    val pid: Long? get() = null
    val events: Flow<AgentEvent>
    suspend fun sendPrompt(text: String)
    suspend fun answerPermission(requestId: String, optionId: String?)
    suspend fun setMode(modeId: String)
    /** Switches the model for the rest of the session. */
    suspend fun setModel(modelId: String) { throw UnsupportedOperationException(WranglerBundle.message("agentAdapter.error.noModels")) }
    /** Sets the effort (thinking) level for the rest of the session. */
    suspend fun setEffort(effortId: String) { throw UnsupportedOperationException(WranglerBundle.message("agentAdapter.error.noEffort")) }
    suspend fun interrupt()
    suspend fun stop()
}
