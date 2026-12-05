package io.github.mlehmoine.wrangler.agents

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * Observed mode (DESIGN §4.2.2), for Claude Code you start yourself in a task's terminal: Claude Code's hooks append
 * each lifecycle event to a per-task inbox file outside the worktree, and Wrangler folds them into the task's status.
 * The hooks go in the worktree's `.claude/settings.local.json`, Claude Code's personal, git-ignored settings.
 */
object ClaudeHooks {
    val EVENTS = listOf("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Notification", "Stop", "SessionEnd")
    /** In every command Wrangler adds, so it can find and remove exactly its own. */
    const val MARKER = "wrangler-hook"
    const val SETTINGS = ".claude/settings.local.json"

    private val PRETTY = Json { prettyPrint = true }

    /**
     * Appends `{"wrangler_t": <epoch seconds>, "e": <the hook's input>}` as one line to [inbox]. Hook input is one JSON
     * object; its line breaks are only whitespace between tokens (JSON strings can't hold raw ones), so dropping them is safe.
     */
    fun command(inbox: Path): String {
        val path = inbox.toString().replace('\\', '/').replace("'", "'\\''")
        return "{ printf '{\"wrangler_t\":%s,\"e\":' \"\$(date +%s)\"; tr -d '\\r\\n'; echo '}'; } >> '$path' # $MARKER"
    }

    /** [settings] (the file's text, or null when there's none) with Wrangler's hooks for [command] added. */
    fun withHooks(settings: String?, command: String): String {
        val root = withoutOurs(parse(settings))
        val hooks = (root["hooks"] as? JsonObject).orEmpty().toMutableMap()
        for (event in EVENTS) {
            val entries = (hooks[event] as? JsonArray).orEmpty().toMutableList()
            entries += buildJsonObject {
                if (event == "PreToolUse" || event == "PostToolUse") put("matcher", "*")
                put("hooks", buildJsonArray { add(buildJsonObject { put("type", "command"); put("command", command) }) })
            }
            hooks[event] = JsonArray(entries)
        }
        return PRETTY.encodeToString(JsonElement.serializer(), JsonObject(root + ("hooks" to JsonObject(hooks)))) + "\n"
    }

    /** [settings] without Wrangler's hooks; null when nothing else is left, so the file can go. */
    fun withoutHooks(settings: String?): String? {
        val root = withoutOurs(parse(settings))
        return if (root.isEmpty()) null else PRETTY.encodeToString(JsonElement.serializer(), root) + "\n"
    }

    fun installed(settings: String?): Boolean = runCatching { settings?.contains(MARKER) == true }.getOrDefault(false)

    private fun parse(text: String?): JsonObject =
        if (text.isNullOrBlank()) JsonObject(emptyMap())
        else JsonFields.LENIENT.parseToJsonElement(text) as? JsonObject ?: error("$SETTINGS isn't a JSON object")

    private fun withoutOurs(root: JsonObject): JsonObject {
        val hooks = root["hooks"] as? JsonObject ?: return root
        val kept = hooks.mapNotNull { (event, value) ->
            val entries = value as? JsonArray ?: return@mapNotNull event to value
            val left = entries.filterNot { e -> (e as? JsonObject)?.get("hooks")?.toString()?.contains(MARKER) == true }
            if (left.isEmpty()) null else event to JsonArray(left)
        }.toMap()
        return JsonObject(if (kept.isEmpty()) root - "hooks" else root + ("hooks" to JsonObject(kept)))
    }

    private fun JsonObject?.orEmpty() = this ?: JsonObject(emptyMap())
    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}

/** What the hooks have said about a terminal session so far. */
data class ObservedState(
    val state: SessionState = SessionState.NotStarted,
    val activity: String? = null,
    val turnStartedAt: Long? = null,
    val lastTurnEndedAt: Long? = null,
    val lastEventAt: Long? = null,
    val plan: PlanProgress? = null,
    val sessionId: String? = null,
    val transcriptPath: String? = null,
) {
    /** One inbox line (see [ClaudeHooks.command]); a line that isn't one is skipped. */
    fun add(line: String): ObservedState {
        val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return this
        val e = o["e"] as? JsonObject ?: return this
        val t = ((o["wrangler_t"] as? JsonPrimitive)?.longOrNull ?: return this) * 1000
        fun str(key: String, from: JsonObject = e) = (from[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val base = copy(lastEventAt = t, sessionId = str("session_id") ?: sessionId, transcriptPath = str("transcript_path") ?: transcriptPath)
        return when (str("hook_event_name")) {
            "SessionStart" -> base.copy(state = SessionState.Idle, activity = null, turnStartedAt = null, plan = null)
            "UserPromptSubmit" -> base.copy(state = SessionState.Working, activity = null, turnStartedAt = t)
            "PreToolUse" -> {
                val input = e["tool_input"] as? JsonObject
                val plan = if (str("tool_name") == "TodoWrite") todos(input) else base.plan
                base.copy(state = SessionState.Working, activity = describeTool(str("tool_name"), input), plan = plan,
                    turnStartedAt = base.turnStartedAt ?: t)
            }
            "PostToolUse" -> base.copy(state = SessionState.Working, turnStartedAt = base.turnStartedAt ?: t)
            "Notification" ->
                if (str("notification_type") == "idle_prompt") base.copy(state = SessionState.Idle)
                else base.copy(state = SessionState.AwaitingPermission, activity = "Waiting for you: " + (str("message") ?: "a permission request"))
            "Stop" -> base.copy(state = SessionState.Idle, activity = null, turnStartedAt = null, lastTurnEndedAt = t)
            "SessionEnd" -> base.copy(state = SessionState.Ended(EndReason.EXITED, null), activity = null, turnStartedAt = null)
            else -> this
        }
    }

    fun toStatus(lastReply: String?, stalled: Boolean) = AgentStatus(
        state = state, activity = activity, lastTurnEndedAt = lastTurnEndedAt, turnStartedAt = turnStartedAt, plan = plan,
        lastReply = lastReply, lastEventAt = lastEventAt, stalled = stalled, observed = true, terminalAgent = "Claude Code",
    )

    companion object {
        fun describeTool(name: String?, input: JsonObject?): String? {
            fun s(key: String) = (input?.get(key) as? JsonPrimitive)?.content
            fun file(key: String) = s(key)?.let { runCatching { Path.of(it).fileName?.toString() }.getOrNull() ?: it }
            return when (name) {
                null -> null
                "Bash" -> s("command")?.lineSequence()?.firstOrNull()?.take(80)?.let { "Running $it" } ?: "Running a command"
                "Edit", "MultiEdit", "Write", "NotebookEdit" -> "Editing " + (file("file_path") ?: file("notebook_path") ?: "a file")
                "Read" -> "Reading " + (file("file_path") ?: "a file")
                "Grep", "Glob" -> "Searching" + (s("pattern")?.let { " for $it" } ?: "")
                "WebFetch", "WebSearch" -> "Searching the web"
                "TodoWrite" -> "Updating the plan"
                "Task", "Agent" -> s("description")?.let { "Agent: $it" } ?: "Running an agent"
                else -> name
            }
        }

        private fun todos(input: JsonObject?): PlanProgress? {
            val items = (input?.get("todos") as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull { t ->
                val text = (t["content"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                PlanItem(text, (t["status"] as? JsonPrimitive)?.content ?: "pending")
            } ?: return null
            return SessionManager.planProgress(items)
        }

        /**
         * The start of Claude Code's last reply, from the end of its transcript ([path]). Best effort: the transcript
         * format isn't a public contract, so anything unexpected gives null.
         */
        fun lastReply(path: Path, maxBytes: Int = 256 * 1024): String? = runCatching {
            val lines = java.io.RandomAccessFile(path.toFile(), "r").use { f ->
                val start = (f.length() - maxBytes).coerceAtLeast(0)
                f.seek(start)
                val bytes = ByteArray((f.length() - start).toInt()).also { f.readFully(it) }
                String(bytes, Charsets.UTF_8).lines().let { if (start > 0) it.drop(1) else it }
            }
            lines.asReversed().firstNotNullOfOrNull { line ->
                val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@firstNotNullOfOrNull null
                if ((o["type"] as? JsonPrimitive)?.content != "assistant") return@firstNotNullOfOrNull null
                val content = (o["message"] as? JsonObject)?.get("content") as? JsonArray ?: return@firstNotNullOfOrNull null
                content.mapNotNull { c -> (c as? JsonObject)?.takeIf { (it["type"] as? JsonPrimitive)?.content == "text" }?.get("text") }
                    .mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("\n").takeIf { it.isNotBlank() }
                    ?.let { SessionManager.lastReplyLine(it) }
            }
        }.getOrNull()

        /** Folds a whole inbox. */
        fun of(lines: Sequence<String>, initial: ObservedState = ObservedState()) = lines.fold(initial) { s, l -> s.add(l) }
    }
}

/** The settings file's path and whether Wrangler's hooks are in it. */
internal fun hooksInstalled(worktree: Path): Boolean =
    worktree.resolve(ClaudeHooks.SETTINGS).let { Files.isRegularFile(it) && ClaudeHooks.installed(runCatching { Files.readString(it) }.getOrNull()) }

/**
 * Claude Code's JSONL transcript as [AgentEvent]s, for the read-only view of a terminal session (DESIGN §4.2.2).
 * Best effort: the format isn't a public contract, so lines it doesn't recognise are skipped, never fatal.
 */
object ClaudeTranscript {
    private const val MAX_OUTPUT = 20_000

    fun events(line: String): List<AgentEvent> {
        val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return emptyList()
        fun str(key: String, from: JsonObject = o) = (from[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if ((o["isSidechain"] as? JsonPrimitive)?.content == "true" || (o["isMeta"] as? JsonPrimitive)?.content == "true") return emptyList()
        val t = str("timestamp")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: System.currentTimeMillis()
        val message = o["message"] as? JsonObject ?: return emptyList()
        val content = message["content"]
        return when (str("type")) {
            "user" -> when (content) {
                is JsonPrimitive -> listOfNotNull(userText(content.content, t))
                is JsonArray -> content.mapNotNull { it as? JsonObject }.flatMap { c ->
                    when (str("type", c)) {
                        "text" -> listOfNotNull(str("text", c)?.let { userText(it, t) })
                        "tool_result" -> listOfNotNull(str("tool_use_id", c)?.let { id ->
                            val failed = (c["is_error"] as? JsonPrimitive)?.content == "true"
                            AgentEvent.ToolCallUpdated(id, status = if (failed) ToolStatus.FAILED else ToolStatus.COMPLETED,
                                output = text(c["content"])?.take(MAX_OUTPUT), t = t)
                        })
                        else -> emptyList()
                    }
                }
                else -> emptyList()
            }
            "assistant" -> (content as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.flatMap { c ->
                val id = str("id", message)
                when (str("type", c)) {
                    "text" -> listOfNotNull(str("text", c)?.takeIf { it.isNotBlank() }?.let { AgentEvent.AssistantDelta(id, it, t) })
                    "thinking" -> listOfNotNull(str("thinking", c)?.takeIf { it.isNotBlank() }?.let { AgentEvent.ThoughtDelta(id, it, t) })
                    "tool_use" -> toolUse(c, t)
                    else -> emptyList()
                }
            }
            else -> emptyList()
        }
    }

    /** Claude Code's own command echoes (`/clear`, its caveats) aren't what you typed. */
    private fun userText(text: String, t: Long): AgentEvent? {
        val s = text.trim()
        if (s.isEmpty() || s.startsWith("<command-") || s.startsWith("<local-command") || s.startsWith("Caveat:")) return null
        return AgentEvent.UserMessage(s, t)
    }

    private fun toolUse(c: JsonObject, t: Long): List<AgentEvent> {
        val id = (c["id"] as? JsonPrimitive)?.content ?: return emptyList()
        val name = (c["name"] as? JsonPrimitive)?.content ?: "Tool"
        val input = c["input"] as? JsonObject
        fun s(key: String) = (input?.get(key) as? JsonPrimitive)?.content
        if (name == "TodoWrite") {
            val items = (input?.get("todos") as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull { td ->
                PlanItem((td["content"] as? JsonPrimitive)?.content ?: return@mapNotNull null, (td["status"] as? JsonPrimitive)?.content ?: "pending")
            } ?: return emptyList()
            return listOf(AgentEvent.PlanUpdated(items, t))
        }
        val kind = when (name) {
            "Bash" -> "execute"; "Read" -> "read"; "Edit", "MultiEdit", "Write", "NotebookEdit" -> "edit"
            "Grep", "Glob" -> "search"; "WebFetch", "WebSearch" -> "fetch"; else -> "other"
        }
        val path = s("file_path") ?: s("notebook_path")
        val diffs = when {
            path == null -> emptyList()
            name == "Edit" -> listOfNotNull(s("new_string")?.let { FileDiff(path, s("old_string"), it) })
            name == "Write" -> listOfNotNull(s("content")?.let { FileDiff(path, null, it) })
            else -> emptyList()
        }
        return listOf(
            AgentEvent.ToolCallStarted(id, kind, ObservedState.describeTool(name, input) ?: name, ToolStatus.IN_PROGRESS, listOfNotNull(path), t),
        ) + if (diffs.isNotEmpty()) listOf(AgentEvent.ToolCallUpdated(id, diffs = diffs, t = t)) else emptyList()
    }

    private fun text(e: JsonElement?): String? = when (e) {
        is JsonPrimitive -> e.content
        is JsonArray -> e.mapNotNull { (it as? JsonObject)?.get("text") as? JsonPrimitive }.joinToString("\n") { it.content }
        else -> null
    }?.takeIf { it.isNotBlank() }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}

/** Claude Code's own session storage, shared by its CLI and its ACP connector (DESIGN §4.2.3). */
object ClaudeSessions {
    /** The transcript of session [id] (`<config dir>/projects/<project>/<id>.jsonl`), or null when the CLI can't resume it. */
    fun transcript(id: String, env: Map<String, String> = io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.shellEnv()): Path? {
        if (!id.matches(Regex("[A-Za-z0-9-]+"))) return null
        val config = env["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(System.getProperty("user.home"), ".claude")
        val projects = config.resolve("projects")
        if (!Files.isDirectory(projects)) return null
        return Files.list(projects).use { dirs -> dirs.toList() }.map { it.resolve("$id.jsonl") }.firstOrNull { Files.isRegularFile(it) }
    }
}
