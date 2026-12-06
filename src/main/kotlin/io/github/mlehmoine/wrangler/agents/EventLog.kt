package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Per-session append-only event log (DESIGN §4.3, §7): `<system>/wrangler/repo-<hash>/sessions/<task-id>/<session-id>.jsonl`.
 * Per task, because agents only promise session ids unique to themselves: two could both use `1`.
 * Assistant deltas are coalesced before writing so logs stay small.
 */
class EventLog(private val dir: Path, private val legacyDir: Path? = null) {
    /** The id comes from the agent: anything but a plain name is replaced, so it can't point outside [dir]. */
    fun file(sessionId: String): Path = dir.resolve(fileName(sessionId))

    /** Where logs were kept before, if [file] isn't there yet. */
    private fun existing(sessionId: String): Path =
        file(sessionId).takeIf { Files.isRegularFile(it) || legacyDir == null } ?: legacyDir!!.resolve(fileName(sessionId))

    fun append(sessionId: String, events: List<AgentEvent>) {
        if (events.isEmpty()) return
        runCatching {
            Files.createDirectories(dir)
            // A resumed session keeps its id: bring its old log along, or its start would vanish from the chat.
            val target = file(sessionId)
            val legacy = legacyDir?.resolve(fileName(sessionId))
            if (legacy != null && !Files.exists(target) && Files.isRegularFile(legacy)) Files.move(legacy, target)
            val text = coalesce(events).joinToString("") { JSON.encodeToString(AgentEvent.serializer(), it) + "\n" }
            Files.writeString(file(sessionId), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }.onFailure { LOG.warn("Could not write event log for $sessionId", it) }
    }

    fun delete(sessionId: String) {
        runCatching { Files.deleteIfExists(file(sessionId)); legacyDir?.let { Files.deleteIfExists(it.resolve(fileName(sessionId))) } }
    }

    /** Malformed lines are skipped, never fatal. */
    fun read(sessionId: String): List<AgentEvent> {
        val f = existing(sessionId)
        if (!Files.isRegularFile(f)) return emptyList()
        return Files.readAllLines(f).mapNotNull { line ->
            if (line.isBlank()) null else runCatching { JSON.decodeFromString(AgentEvent.serializer(), line) }.getOrNull()
        }
    }

    companion object {
        private val LOG = logger<EventLog>()

        private fun fileName(sessionId: String) = safeName(sessionId) + ".jsonl"

        /** A single, harmless path segment. */
        fun safeName(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").replace("..", "__")
        /**
         * Defaults are written: an event's time defaults to "now", and a default that is only compared at write time
         * would drop the time whenever the event is logged in the millisecond it happened. Nulls are still left out.
         */
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val JSON = Json { ignoreUnknownKeys = true; classDiscriminator = "type"; encodeDefaults = true; explicitNulls = false }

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
