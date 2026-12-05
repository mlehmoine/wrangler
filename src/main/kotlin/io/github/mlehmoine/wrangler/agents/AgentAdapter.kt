package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.extensions.ExtensionPointName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path

/** Agent adapter SPI (DESIGN §4.1). Claude Code is the only one shipped in v1. */
interface AgentAdapter {
    val id: String
    val displayName: String
    fun availability(): Availability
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
)

/** Client-side file operations offered to the agent (ACP `fs/read_text_file`, `fs/write_text_file`). */
interface ClientFileOps {
    suspend fun read(path: Path, line: Int?, limit: Int?): String
    suspend fun write(path: Path, content: String)
}

interface AgentSession {
    val sessionId: String
    val events: Flow<AgentEvent>
    suspend fun sendPrompt(text: String)
    suspend fun answerPermission(requestId: String, optionId: String?)
    suspend fun setMode(modeId: String)
    /** Switches the model for the rest of the session. */
    suspend fun setModel(modelId: String) { throw UnsupportedOperationException("This agent can't switch models") }
    /** Sets the effort (thinking) level for the rest of the session. */
    suspend fun setEffort(effortId: String) { throw UnsupportedOperationException("This agent has no effort setting") }
    suspend fun interrupt()
    suspend fun stop()
}
