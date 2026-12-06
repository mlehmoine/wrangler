package io.github.mlehmoine.wrangler.agents

import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Normalized agent events (DESIGN §4.3). Everything the UI shows is derived from one stream of these per
 * session, and they are appended to a per-session log on disk so chats survive IDE restarts.
 */
@Serializable
sealed interface AgentEvent {
    /** Epoch millis. */
    val t: Long

    @Serializable @SerialName("session_started")
    data class SessionStarted(val sessionId: String, val agentId: String, val resumed: Boolean = false, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("session_ended")
    data class SessionEnded(val reason: EndReason, val exitCode: Int? = null, val message: String? = null, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("user_message")
    data class UserMessage(val text: String, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("assistant_delta")
    data class AssistantDelta(val messageId: String?, val text: String, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("thought_delta")
    data class ThoughtDelta(val messageId: String?, val text: String, override val t: Long = now()) : AgentEvent

    /**
     * [subagent]: the call starts a sub-agent (Claude Code's Agent/Task tool); it runs until the sub-agent is done.
     * [parentId]: made by the sub-agent that call [parentId] started, not by the agent itself.
     */
    @Serializable @SerialName("tool_call")
    data class ToolCallStarted(
        val id: String,
        val kind: String,
        val title: String,
        val status: ToolStatus = ToolStatus.PENDING,
        val locations: List<String> = emptyList(),
        val parentId: String? = null,
        val subagent: Boolean = false,
        override val t: Long = now(),
    ) : AgentEvent

    /** Partial update: null fields are unchanged. */
    @Serializable @SerialName("tool_call_update")
    data class ToolCallUpdated(
        val id: String,
        val kind: String? = null,
        val title: String? = null,
        val status: ToolStatus? = null,
        val locations: List<String>? = null,
        val output: String? = null,
        val diffs: List<FileDiff>? = null,
        val parentId: String? = null,
        val subagent: Boolean? = null,
        override val t: Long = now(),
    ) : AgentEvent

    @Serializable @SerialName("plan")
    data class PlanUpdated(val items: List<PlanItem>, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("permission_requested")
    data class PermissionRequested(
        val requestId: String,
        val toolCallId: String?,
        val title: String,
        val kind: String?,
        val options: List<PermissionOption>,
        val diffs: List<FileDiff> = emptyList(),
        val detail: String? = null,
        override val t: Long = now(),
    ) : AgentEvent

    /** [optionId] null means cancelled. */
    @Serializable @SerialName("permission_resolved")
    data class PermissionResolved(val requestId: String, val optionId: String?, override val t: Long = now()) : AgentEvent

    /** [autonomous]: the agent carried on by itself, outside any prompt (e.g. a background command it started finished). */
    @Serializable @SerialName("turn_started")
    data class TurnStarted(val autonomous: Boolean = false, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("turn_ended")
    data class TurnEnded(val stopReason: String, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("usage")
    data class Usage(val usedTokens: Long, val contextSize: Long, val cost: String? = null, override val t: Long = now()) : AgentEvent

    /** The model the session uses ([currentModelId]) and, when known, every model it offers. */
    @Serializable @SerialName("model")
    data class ModelChanged(val currentModelId: String, val available: List<SessionModel>? = null, override val t: Long = now()) : AgentEvent

    /**
     * The effort (thinking) level in use and, when known, the levels offered. They depend on the model:
     * [currentEffortId] null with an empty [available] means the current model has no effort setting.
     */
    @Serializable @SerialName("effort")
    data class EffortChanged(val currentEffortId: String?, val available: List<SessionModel>? = null, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("mode")
    data class ModeChanged(val currentModeId: String, val available: List<SessionMode>? = null, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("title")
    data class TitleChanged(val title: String, override val t: Long = now()) : AgentEvent

    @Serializable @SerialName("error")
    data class Error(val message: String, val recoverable: Boolean = true, override val t: Long = now()) : AgentEvent

    /**
     * Which login the agent is using. Only the display label and kind are kept (never email/org).
     * [subscription] is true for a Claude account login, false for an API key or other billing.
     */
    @Serializable @SerialName("account")
    data class Account(val label: String, val kind: String, val subscription: Boolean, val authenticated: Boolean = true, override val t: Long = now()) : AgentEvent

    /** Wrangler's own notes in the transcript, e.g. "Resumed after restart". */
    @Serializable @SerialName("note")
    data class Note(val text: String, override val t: Long = now()) : AgentEvent

    companion object {
        fun now() = System.currentTimeMillis()
    }
}

@Serializable enum class EndReason { STOPPED, EXITED, FAILED }

@Serializable enum class ToolStatus {
    @SerialName("pending") PENDING,
    @SerialName("in_progress") IN_PROGRESS,
    @SerialName("completed") COMPLETED,
    @SerialName("failed") FAILED;

    val finished get() = this == COMPLETED || this == FAILED
}

@Serializable data class FileDiff(val path: String, val oldText: String?, val newText: String)

@Serializable data class PlanItem(val text: String, val status: String)

@Serializable data class PermissionOption(val id: String, val name: String, val kind: String) {
    val allows get() = kind.startsWith("allow")
}

@Serializable data class SessionMode(val id: String, val name: String, val description: String? = null)

@Serializable data class SessionModel(val id: String, val name: String, val description: String? = null) {
    /** "Default (recommended)" says nothing about which model it is; its description does ("Opus 5.5"). */
    val label: String get() =
        if (id == "default" && !description.isNullOrBlank()) WranglerBundle.message("agentEvent.model.default", description) else name
}

/** Modes the Claude Code ACP adapter offers, for choosing one before a session has reported its own list. */
object SessionModes {
    const val AUTO = "auto"
    val CLAUDE: List<SessionMode> get() = listOf(
        SessionMode("default", WranglerBundle.message("agentEvent.mode.default"), WranglerBundle.message("agentEvent.mode.default.description")),
        SessionMode("acceptEdits", WranglerBundle.message("agentEvent.mode.acceptEdits"), WranglerBundle.message("agentEvent.mode.acceptEdits.description")),
        SessionMode("plan", WranglerBundle.message("agentEvent.mode.plan"), WranglerBundle.message("agentEvent.mode.plan.description")),
        SessionMode(AUTO, WranglerBundle.message("agentEvent.mode.auto"), WranglerBundle.message("agentEvent.mode.auto.description")),
        SessionMode("bypassPermissions", WranglerBundle.message("agentEvent.mode.bypassPermissions"), WranglerBundle.message("agentEvent.mode.bypassPermissions.description")),
    )
}
