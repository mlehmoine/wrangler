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
        lastReply = lastReply, lastEventAt = lastEventAt, stalled = stalled, observed = true,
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
