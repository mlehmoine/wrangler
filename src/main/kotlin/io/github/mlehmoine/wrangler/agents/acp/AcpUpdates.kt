package io.github.mlehmoine.wrangler.agents.acp

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.JsonFields.str

import io.github.mlehmoine.wrangler.agents.JsonFields.stringList
import io.github.mlehmoine.wrangler.agents.JsonFields.stringMap
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.FileDiff
import io.github.mlehmoine.wrangler.agents.PermissionOption
import io.github.mlehmoine.wrangler.agents.PlanItem
import io.github.mlehmoine.wrangler.agents.SessionMode
import io.github.mlehmoine.wrangler.agents.SessionModel
import io.github.mlehmoine.wrangler.agents.ToolStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure mapping from ACP v1 messages to [AgentEvent]s. Unknown update kinds are ignored, so newer agents
 * don't break older Wrangler builds.
 */
object AcpUpdates {
    private const val MAX_OUTPUT = 20_000

    /**
     * `session/update` params.update → events.
     *
     * Claude Code's sub-agents (its Agent/Task tool) report in the same stream, each update tagged with
     * `_meta.claudeCode.parentToolUseId`: the id of the Agent call that started the sub-agent. Their tool calls keep that
     * id ([AgentEvent.ToolCallStarted.parentId]). Their messages and thoughts are dropped: they're the sub-agent's working
     * notes, not the agent's reply, and the sub-agent's report comes back as the Agent call's result.
     */
    fun map(update: JsonObject): List<AgentEvent> = when (update.str("sessionUpdate")) {
        "agent_message_chunk" -> if (parentToolUseId(update) != null) emptyList()
            else listOfNotNull(text(update)?.let { AgentEvent.AssistantDelta(update.str("messageId"), it) })
        "agent_thought_chunk" -> if (parentToolUseId(update) != null) emptyList()
            else listOfNotNull(text(update)?.let { AgentEvent.ThoughtDelta(update.str("messageId"), it) })
        "user_message_chunk" -> listOfNotNull(text(update)?.let { AgentEvent.UserMessage(it) })
        "tool_call" -> listOf(
            AgentEvent.ToolCallStarted(
                id = update.str("toolCallId").orEmpty(),
                kind = update.str("kind") ?: "other",
                title = update.str("title").orEmpty(),
                status = status(update.str("status")) ?: ToolStatus.PENDING,
                locations = locations(update["locations"]) ?: emptyList(),
                parentId = parentToolUseId(update),
                subagent = startsSubagent(update) == true,
            )
        )
        "tool_call_update" -> listOf(toolUpdate(update))
        "plan" -> listOf(AgentEvent.PlanUpdated(planEntries(update["entries"])))
        // Unstable plan operations (if an agent sends them even though we don't opt in).
        "plan_update" -> listOf(AgentEvent.PlanUpdated(planEntries((update["plan"] as? JsonObject)?.get("entries"))))
        "plan_removed" -> listOf(AgentEvent.PlanUpdated(emptyList()))
        "current_mode_update" -> listOfNotNull(update.str("currentModeId")?.let { AgentEvent.ModeChanged(it) })
        "config_option_update" -> listOfNotNull(model(update["configOptions"]), effort(update["configOptions"]))
        "session_info_update" -> listOfNotNull(update.str("title")?.let { AgentEvent.TitleChanged(it) })
        "usage_update" -> listOf(
            AgentEvent.Usage(
                usedTokens = (update["used"] as? JsonPrimitive)?.longOrNull ?: 0,
                contextSize = (update["size"] as? JsonPrimitive)?.longOrNull ?: 0,
                cost = (update["cost"] as? JsonObject)?.let { c ->
                    val amount = (c["amount"] as? JsonPrimitive)?.doubleOrNull ?: return@let null
                    "%.2f %s".format(amount, c.str("currency").orEmpty())
                },
            )
        )
        "notice" -> listOfNotNull(update.str("title")?.let { AgentEvent.Note(listOfNotNull(it, update.str("description")).joinToString(": ")) })
        else -> emptyList()
    }

    fun toolUpdate(u: JsonObject): AgentEvent.ToolCallUpdated {
        val content = u["content"] as? JsonArray
        return AgentEvent.ToolCallUpdated(
            id = u.str("toolCallId").orEmpty(),
            kind = u.str("kind"),
            title = u.str("title"),
            status = status(u.str("status")),
            locations = locations(u["locations"]),
            output = content?.let { contentText(it) },
            diffs = content?.let { diffs(it) }?.takeIf { it.isNotEmpty() },
            parentId = parentToolUseId(u),
            subagent = startsSubagent(u),
        )
    }

    private fun claudeMeta(update: JsonObject) = (update["_meta"] as? JsonObject)?.get("claudeCode") as? JsonObject

    /** The Agent call whose sub-agent sent [update], if a sub-agent did. */
    fun parentToolUseId(update: JsonObject): String? = claudeMeta(update)?.str("parentToolUseId")?.takeIf { it.isNotBlank() }

    /** Whether the tool call starts a sub-agent; null when the update doesn't say which tool it is. */
    private fun startsSubagent(update: JsonObject): Boolean? = claudeMeta(update)?.str("toolName")?.let { it in SUBAGENT_TOOLS }

    /** Claude Code's tools that start a sub-agent ("Task" before it was renamed). */
    val SUBAGENT_TOOLS = setOf("Agent", "Task")

    /** `session/request_permission` params → event. */
    fun permission(requestId: String, params: JsonObject): AgentEvent.PermissionRequested {
        val tool = params["toolCall"] as? JsonObject ?: JsonObject(emptyMap())
        val content = tool["content"] as? JsonArray
        return AgentEvent.PermissionRequested(
            requestId = requestId,
            toolCallId = tool.str("toolCallId"),
            title = tool.str("title") ?: WranglerBundle.message("acpUpdates.permission.title"),
            kind = tool.str("kind"),
            options = (params["options"] as? JsonArray).orEmpty().mapNotNull { o ->
                (o as? JsonObject)?.let { PermissionOption(it.str("optionId") ?: return@mapNotNull null, it.str("name").orEmpty(), it.str("kind").orEmpty()) }
            },
            diffs = content?.let { diffs(it) }.orEmpty(),
            detail = content?.let { contentText(it) },
        )
    }

    /**
     * Claude adapter auth notifications → [AgentEvent.Account]. Handles the standard `auth/status_update`
     * (accounts list) and the older `_auth/status_update` (single authStatus). Email/org are dropped here.
     */
    fun account(method: String, params: JsonObject): AgentEvent.Account? = when (method) {
        "auth/status_update" -> {
            val authenticated = params.str("state") == "authenticated"
            val accounts = (params["accounts"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val active = accounts.firstOrNull { (it["active"] as? JsonPrimitive)?.content == "true" } ?: accounts.firstOrNull()
            val kind = ((active?.get("_meta") as? JsonObject)?.get("claudeCode") as? JsonObject)?.str("kind") ?: "unknown"
            when {
                !authenticated -> AgentEvent.Account(WranglerBundle.message("acpUpdates.account.notLoggedIn"), kind, subscription = false, authenticated = false)
                active == null -> null
                else -> AgentEvent.Account(active.str("label") ?: kind, kind, subscription = kind == "account")
            }
        }
        "_auth/status_update" -> {
            val s = params["authStatus"] as? JsonObject
            val kind = s?.str("kind")
            if (s == null || kind == null) null
            else AgentEvent.Account(s.str("label") ?: kind, kind, subscription = kind == "account")
        }
        else -> null
    }

    /**
     * The model select among session config options (`configOptions` in session/new, resume, load and
     * set_config_option results, and in `config_option_update`): the option whose category is "model".
     */
    fun model(configOptions: JsonElement?): AgentEvent.ModelChanged? {
        val option = select(configOptions, MODEL) ?: return null
        val current = option.str("currentValue") ?: return null
        return AgentEvent.ModelChanged(current, choices(option))
    }

    /**
     * The effort select (category "thought_level"). Levels depend on the model, so a full option list
     * without one means the current model has no effort setting.
     */
    fun effort(configOptions: JsonElement?): AgentEvent.EffortChanged? {
        if (configOptions !is JsonArray) return null
        val option = select(configOptions, EFFORT) ?: return AgentEvent.EffortChanged(null, emptyList())
        return AgentEvent.EffortChanged(option.str("currentValue"), choices(option))
    }

    /** Id of the model config option (to send to session/set_config_option), usually "model". */
    fun modelOptionId(configOptions: JsonElement?): String? = select(configOptions, MODEL)?.str("id")

    /** Id of the effort config option, usually "effort". */
    fun effortOptionId(configOptions: JsonElement?): String? = select(configOptions, EFFORT)?.str("id")

    private const val MODEL = "model"
    private const val EFFORT = "thought_level"

    private fun select(configOptions: JsonElement?, category: String): JsonObject? = (configOptions as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>()
        .firstOrNull { it.str("category") == category && it.str("type") == "select" }

    private fun choices(option: JsonObject) = (option["options"] as? JsonArray).orEmpty().mapNotNull { o ->
        (o as? JsonObject)?.let { SessionModel(it.str("value") ?: return@mapNotNull null, it.str("name").orEmpty(), it.str("description")) }
    }

    /** `modes` from session/new, session/load, session/resume results. */
    fun modes(result: JsonObject): AgentEvent.ModeChanged? {
        val modes = result["modes"] as? JsonObject ?: return null
        val current = modes.str("currentModeId") ?: return null
        val available = (modes["availableModes"] as? JsonArray).orEmpty().mapNotNull { m ->
            (m as? JsonObject)?.let { SessionMode(it.str("id") ?: return@mapNotNull null, it.str("name").orEmpty(), it.str("description")) }
        }
        return AgentEvent.ModeChanged(current, available)
    }

    private fun text(update: JsonObject): String? {
        val c = update["content"] as? JsonObject ?: return null
        return when (c.str("type")) {
            "text" -> c.str("text")
            "resource_link" -> "[${c.str("name")}](${c.str("uri")})"
            else -> null
        }
    }

    private fun status(s: String?): ToolStatus? = when (s) {
        "pending" -> ToolStatus.PENDING
        "in_progress" -> ToolStatus.IN_PROGRESS
        "completed" -> ToolStatus.COMPLETED
        "failed" -> ToolStatus.FAILED
        else -> null
    }

    private fun locations(e: JsonElement?): List<String>? =
        (e as? JsonArray)?.mapNotNull { (it as? JsonObject)?.str("path") }

    private fun contentText(content: JsonArray): String? = content.mapNotNull { item ->
        val o = item as? JsonObject ?: return@mapNotNull null
        if (o.str("type") != "content") return@mapNotNull null
        (o["content"] as? JsonObject)?.takeIf { it.str("type") == "text" }?.str("text")
    }.joinToString("\n").takeIf { it.isNotEmpty() }?.let { if (it.length > MAX_OUTPUT) it.take(MAX_OUTPUT) + "\n…" else it }

    private fun diffs(content: JsonArray): List<FileDiff> = content.mapNotNull { item ->
        val o = item as? JsonObject ?: return@mapNotNull null
        if (o.str("type") != "diff") return@mapNotNull null
        FileDiff(o.str("path") ?: return@mapNotNull null, o.str("oldText"), o.str("newText").orEmpty())
    }

    private fun planEntries(e: JsonElement?): List<PlanItem> = (e as? JsonArray).orEmpty().mapNotNull { x ->
        (x as? JsonObject)?.let { PlanItem(it.str("content").orEmpty(), it.str("status") ?: "pending") }
    }

    /** `initialize` → `authMethods`: `[{id, name, description?, type?, args?, env?, vars?}]`. */
    fun authMethods(element: JsonElement?): List<io.github.mlehmoine.wrangler.agents.AuthMethod> =
        (element as? JsonArray)?.mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            io.github.mlehmoine.wrangler.agents.AuthMethod(
                id = id,
                name = o.str("name") ?: id,
                description = o.str("description"),
                type = o.str("type") ?: "agent",
                args = o.stringList("args"),
                env = o.stringMap("env"),
                vars = (o["vars"] as? JsonArray)?.mapNotNull { v ->
                    (v as? JsonPrimitive)?.content ?: ((v as? JsonObject)?.get("name") as? JsonPrimitive)?.content
                }.orEmpty(),
            )
        }.orEmpty()
}
