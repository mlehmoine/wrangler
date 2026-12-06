package io.github.mlehmoine.wrangler.agents

import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * Observed mode (DESIGN §4.2.2), for Claude Code you start yourself in a task's terminal: Claude Code's hooks write
 * each lifecycle event to a per-task inbox directory outside the worktree, and Wrangler folds them into the task's
 * status. The hooks go in the worktree's `.claude/settings.local.json`, Claude Code's personal, git-ignored settings.
 */
object ClaudeHooks {
    val EVENTS = listOf("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Notification", "Stop", "SessionEnd")
    /** In every command Wrangler adds, so it can find and remove exactly its own. */
    const val MARKER = "wrangler-hook"
    const val SETTINGS = ".claude/settings.local.json"

    private val PRETTY = Json { prettyPrint = true }

    /** Set in the environment of the agents Wrangler runs in its chat: their Claude Code reads the same settings. */
    const val CHAT_ENV = "WRANGLER_CHAT"

    /**
     * Writes the hook's input (one JSON object) to a file of its own in [inbox]: `mktemp` makes a unique file, which
     * is renamed to `.json` once written, so Wrangler only ever sees whole events, and hooks running at the same time
     * (parallel tool calls) can't mix theirs. Its line breaks are only whitespace between tokens (JSON strings can't
     * hold raw ones), so dropping them is safe. Does nothing inside Wrangler's own chat sessions ([CHAT_ENV]).
     *
     * Every path reads all of stdin: Claude Code writes the input to the hook's pipe, and a hook that exits without
     * reading it (more than a pipe holds: a big file read or written) makes that write fail.
     */
    fun command(inbox: Path): String {
        val dir = inbox.toString().replace('\\', '/').replace("'", "'\\''")
        return "[ -z \"\$$CHAT_ENV\" ] || { cat >/dev/null; exit 0; }; " +
            "t=\$(mktemp '$dir'/\"\$(date +%s)-XXXXXXXX\" 2>/dev/null) && tr -d '\\r\\n' > \"\$t\" && mv -f \"\$t\" \"\$t.json\" || cat >/dev/null # $MARKER"
    }

    /**
     * The events in [inbox] (each event's JSON, and when it was written), oldest first, removing them. Files a hook
     * left half-written (it died before the rename) are removed once they're a minute old.
     */
    fun drain(inbox: Path, now: Long = System.currentTimeMillis()): List<Pair<String, Long>> {
        val files = runCatching { Files.list(inbox).use { it.toList() } }.getOrNull() ?: return emptyList()
        files.filter { !it.fileName.toString().endsWith(".json") }.forEach { f ->
            if (runCatching { now - Files.getLastModifiedTime(f).toMillis() > 60_000 }.getOrDefault(false)) runCatching { Files.delete(f) }
        }
        return files.filter { it.fileName.toString().endsWith(".json") }
            .mapNotNull { f -> runCatching { f to Files.getLastModifiedTime(f).toMillis() }.getOrNull() }
            // By file time. Where the file system keeps whole seconds only (HFS+, FAT, SMB), events of the same second
            // can't be told apart: their order is a guess. APFS, ext4 and NTFS keep finer times.
            .sortedWith(compareBy({ it.second }, { it.first.fileName.toString() }))
            .mapNotNull { (f, t) ->
                val text = runCatching { String(Files.readAllBytes(f), Charsets.UTF_8) }.getOrNull()
                runCatching { Files.delete(f) }
                text?.let { it to t }
            }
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

    /** Whether [settings] has Wrangler's hooks, with [command], for every event. */
    fun hasHooks(settings: String, command: String): Boolean {
        val hooks = parse(settings)["hooks"] as? JsonObject ?: return false
        return EVENTS.all { event ->
            (hooks[event] as? JsonArray).orEmpty().any { entry ->
                ((entry as? JsonObject)?.get("hooks") as? JsonArray).orEmpty().any { h ->
                    ((h as? JsonObject)?.get("command") as? kotlinx.serialization.json.JsonPrimitive)?.content == command
                }
            }
        }
    }

    /** [settings] without Wrangler's hooks; null when nothing else is left, so the file can go. */
    fun withoutHooks(settings: String?): String? {
        val root = withoutOurs(parse(settings))
        return if (root.isEmpty()) null else PRETTY.encodeToString(JsonElement.serializer(), root) + "\n"
    }

    private fun parse(text: String?): JsonObject =
        if (text.isNullOrBlank()) JsonObject(emptyMap())
        else JsonFields.LENIENT.parseToJsonElement(text) as? JsonObject ?: error(WranglerBundle.message("observedMode.error.notObject", SETTINGS))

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
    /**
     * Sub-agents at work, by the id of the Agent call that started each: from its `PreToolUse` to its `PostToolUse`.
     * A sub-agent started in the background returns from that call at once, so it isn't seen once launched.
     */
    val subagents: Map<String, String> = emptyMap(),
) {
    /** One hook event's input, written at [t] (see [ClaudeHooks.command]); anything that isn't one is skipped. */
    fun add(event: String, t: Long): ObservedState {
        val e = runCatching { Json.parseToJsonElement(event).jsonObject }.getOrNull() ?: return this
        fun str(key: String, from: JsonObject = e) = (from[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val base = copy(lastEventAt = t, sessionId = str("session_id") ?: sessionId, transcriptPath = str("transcript_path") ?: transcriptPath)
        return when (str("hook_event_name")) {
            "SessionStart" -> base.copy(state = SessionState.Idle, activity = null, turnStartedAt = null, plan = null, subagents = emptyMap())
            "UserPromptSubmit" -> base.copy(state = SessionState.Working, activity = null, turnStartedAt = t)
            "PreToolUse" -> {
                val input = e["tool_input"] as? JsonObject
                val plan = if (str("tool_name") == "TodoWrite") planItems(input)?.let(SessionManager::planProgress) else base.plan
                val started = if (str("tool_name") in io.github.mlehmoine.wrangler.agents.acp.AcpUpdates.SUBAGENT_TOOLS)
                    base.subagents + ((str("tool_use_id") ?: "t$t") to ((input?.get("description") as? JsonPrimitive)?.content ?: WranglerBundle.message("observedMode.subagent")))
                    else base.subagents
                base.copy(state = SessionState.Working, activity = describeTool(str("tool_name"), input), plan = plan,
                    turnStartedAt = base.turnStartedAt ?: t, subagents = started)
            }
            "PostToolUse" -> base.copy(state = SessionState.Working, turnStartedAt = base.turnStartedAt ?: t,
                subagents = str("tool_use_id")?.let { base.subagents - it } ?: base.subagents)
            "Notification" -> when (str("notification_type")) {
                "idle_prompt" -> base.copy(state = SessionState.Idle)
                // Older Claude Code sends no type, only for permission prompts.
                "permission_prompt", "elicitation_dialog", null ->
                    base.copy(state = SessionState.AwaitingPermission, activity = WranglerBundle.message("agentStatus.waitingForApproval", str("message") ?: WranglerBundle.message("observedMode.status.awaitingApproval.default")))
                else -> base   // e.g. auth_success: nothing for you to do
            }
            // The turn is over: any sub-agent it waited for is done (one whose PostToolUse never came, e.g. interrupted).
            "Stop" -> base.copy(state = SessionState.Idle, activity = null, turnStartedAt = null, lastTurnEndedAt = t, subagents = emptyMap())
            "SessionEnd" -> base.copy(state = SessionState.Ended(EndReason.EXITED, null), activity = null, turnStartedAt = null, subagents = emptyMap())
            else -> this
        }
    }

    fun toStatus(lastReply: String?, stalled: Boolean) = AgentStatus(
        state = state, activity = activity, lastTurnEndedAt = lastTurnEndedAt, turnStartedAt = turnStartedAt, plan = plan,
        lastReply = lastReply, lastEventAt = lastEventAt, stalled = stalled, observed = true, terminalAgent = "Claude Code",
        subagents = subagents.values.map { SubagentActivity(it) },
    )

    companion object {
        /** Claude Code's tool names → ACP tool kinds, for the chat's tool cards. */
        fun toolKind(name: String): String = when (name) {
            "Bash" -> "execute"; "Read" -> "read"; "Edit", "MultiEdit", "Write", "NotebookEdit" -> "edit"
            "Grep", "Glob" -> "search"; "WebFetch", "WebSearch" -> "fetch"; else -> "other"
        }

        fun describeTool(name: String?, input: JsonObject?): String? {
            fun s(key: String) = (input?.get(key) as? JsonPrimitive)?.content
            fun file(key: String) = s(key)?.let { runCatching { Path.of(it).fileName?.toString() }.getOrNull() ?: it }
            return when (name) {
                null -> null
                "Bash" -> s("command")?.lineSequence()?.firstOrNull()?.take(80)?.let { WranglerBundle.message("observedMode.tool.running", it) } ?: WranglerBundle.message("observedMode.tool.runningCommand")
                "Edit", "MultiEdit", "Write", "NotebookEdit" -> WranglerBundle.message("observedMode.tool.editing", file("file_path") ?: file("notebook_path") ?: WranglerBundle.message("observedMode.tool.aFile"))
                "Read" -> WranglerBundle.message("observedMode.tool.reading", file("file_path") ?: WranglerBundle.message("observedMode.tool.aFile"))
                "Grep", "Glob" -> s("pattern")?.let { WranglerBundle.message("observedMode.tool.searchingFor", it) } ?: WranglerBundle.message("observedMode.tool.searching")
                "WebFetch", "WebSearch" -> WranglerBundle.message("observedMode.tool.searchingWeb")
                "TodoWrite" -> WranglerBundle.message("observedMode.tool.updatingPlan")
                "Task", "Agent" -> s("description")?.let { WranglerBundle.message("observedMode.tool.agent", it) } ?: WranglerBundle.message("observedMode.tool.runningAgent")
                else -> name
            }
        }

        /** TodoWrite's input as a plan; null when it has no `todos` list. */
        fun planItems(input: JsonObject?): List<PlanItem>? =
            (input?.get("todos") as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull { t ->
                val text = (t["content"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                PlanItem(text, (t["status"] as? JsonPrimitive)?.content ?: "pending")
            }

        /**
         * The start of Claude Code's last reply, from the end of its transcript ([path]). Best effort: the transcript
         * format isn't a public contract, so anything unexpected gives null.
         */
        fun lastReply(path: Path, maxBytes: Int = 256 * 1024): String? = runCatching {
            val lines = io.github.mlehmoine.wrangler.util.TextFiles.tail(path, maxBytes.toLong()).lines()
            lines.asReversed().firstNotNullOfOrNull { line ->
                val o = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@firstNotNullOfOrNull null
                if ((o["type"] as? JsonPrimitive)?.content != "assistant") return@firstNotNullOfOrNull null
                val content = (o["message"] as? JsonObject)?.get("content") as? JsonArray ?: return@firstNotNullOfOrNull null
                content.mapNotNull { c -> (c as? JsonObject)?.takeIf { (it["type"] as? JsonPrimitive)?.content == "text" }?.get("text") }
                    .mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("\n").takeIf { it.isNotBlank() }
                    ?.let { SessionManager.lastReplyLine(it) }
            }
        }.getOrNull()

        /** Folds events from [ClaudeHooks.drain]. */
        fun of(events: List<Pair<String, Long>>, initial: ObservedState = ObservedState()) = events.fold(initial) { s, (e, t) -> s.add(e, t) }
    }
}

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
        val name = (c["name"] as? JsonPrimitive)?.content ?: WranglerBundle.message("observedMode.tool.default")
        val input = c["input"] as? JsonObject
        fun s(key: String) = (input?.get(key) as? JsonPrimitive)?.content
        if (name == "TodoWrite") return listOfNotNull(ObservedState.planItems(input)?.let { AgentEvent.PlanUpdated(it, t) })
        val kind = ObservedState.toolKind(name)
        val path = s("file_path") ?: s("notebook_path")
        val diffs = when {
            path == null -> emptyList()
            name == "Edit" -> listOfNotNull(s("new_string")?.let { FileDiff(path, s("old_string"), it) })
            name == "Write" -> listOfNotNull(s("content")?.let { FileDiff(path, null, it) })
            else -> emptyList()
        }
        return listOf(
            AgentEvent.ToolCallStarted(id, kind, ObservedState.describeTool(name, input) ?: name, ToolStatus.IN_PROGRESS, listOfNotNull(path),
                subagent = name in io.github.mlehmoine.wrangler.agents.acp.AcpUpdates.SUBAGENT_TOOLS, t = t),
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
