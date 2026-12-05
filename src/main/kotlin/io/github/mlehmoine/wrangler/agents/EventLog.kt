package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Per-session append-only event log (DESIGN §4.3, §7): `<system>/wrangler/<project-hash>/<session-id>.jsonl`.
 * Assistant deltas are coalesced before writing so logs stay small.
 */
class EventLog(private val dir: Path) {
    fun file(sessionId: String): Path = dir.resolve("$sessionId.jsonl")

    fun append(sessionId: String, events: List<AgentEvent>) {
        if (events.isEmpty()) return
        runCatching {
            Files.createDirectories(dir)
            val text = coalesce(events).joinToString("") { JSON.encodeToString(AgentEvent.serializer(), it) + "\n" }
            Files.writeString(file(sessionId), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }.onFailure { LOG.warn("Couldn't write event log for $sessionId", it) }
    }

    /** Malformed lines are skipped, never fatal. */
    fun read(sessionId: String): List<AgentEvent> {
        val f = file(sessionId)
        if (!Files.isRegularFile(f)) return emptyList()
        return Files.readAllLines(f).mapNotNull { line ->
            if (line.isBlank()) null else runCatching { JSON.decodeFromString(AgentEvent.serializer(), line) }.getOrNull()
        }
    }

    companion object {
        private val LOG = logger<EventLog>()
        val JSON = Json { ignoreUnknownKeys = true; classDiscriminator = "type"; encodeDefaults = false }

        /** Merges consecutive deltas of the same message. */
        fun coalesce(events: List<AgentEvent>): List<AgentEvent> {
            val out = ArrayList<AgentEvent>(events.size)
            for (e in events) {
                val last = out.lastOrNull()
                when {
                    e is AgentEvent.AssistantDelta && last is AgentEvent.AssistantDelta && last.messageId == e.messageId ->
                        out[out.lastIndex] = last.copy(text = last.text + e.text)
                    e is AgentEvent.ThoughtDelta && last is AgentEvent.ThoughtDelta && last.messageId == e.messageId ->
                        out[out.lastIndex] = last.copy(text = last.text + e.text)
                    else -> out += e
                }
            }
            return out
        }
    }
}
