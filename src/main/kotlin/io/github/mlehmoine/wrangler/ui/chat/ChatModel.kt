package io.github.mlehmoine.wrangler.ui.chat

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.FileDiff
import io.github.mlehmoine.wrangler.agents.PermissionOption
import io.github.mlehmoine.wrangler.agents.PlanItem
import io.github.mlehmoine.wrangler.agents.SessionMode
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.agents.ToolStatus

/** UI-free chat items (DESIGN §6.3). [key] is stable for LazyColumn. */
sealed interface ChatItem {
    val key: String

    data class UserMsg(override val key: String, val text: String) : ChatItem
    data class AssistantMsg(override val key: String, val messageId: String?, val markdown: String, val streaming: Boolean) : ChatItem
    data class Thought(override val key: String, val messageId: String?, val text: String) : ChatItem
    data class ToolCard(
        override val key: String,
        val id: String,
        val kind: String,
        val title: String,
        val status: ToolStatus,
        val locations: List<String>,
        val output: String?,
        val diffs: List<FileDiff>,
        val startedAt: Long,
        val finishedAt: Long?,
        /** Made by the sub-agent of the Agent call [parentId] (see [AgentEvent.ToolCallStarted]). */
        val parentId: String? = null,
        /** Starts a sub-agent. */
        val subagent: Boolean = false,
    ) : ChatItem {
        val durationMs get() = finishedAt?.let { it - startedAt }
    }
    data class PermissionCard(
        override val key: String,
        val requestId: String,
        val title: String,
        val kind: String?,
        val options: List<PermissionOption>,
        val diffs: List<FileDiff>,
        val detail: String?,
        /** Null while pending; the chosen option's name, or "Cancelled". */
        val outcome: String?,
    ) : ChatItem
    data class SystemNote(override val key: String, val text: String, val error: Boolean = false) : ChatItem
}

data class ChatState(
    val items: List<ChatItem> = emptyList(),
    val plan: List<PlanItem> = emptyList(),
    val modes: List<SessionMode> = emptyList(),
    val currentMode: String? = null,
    val models: List<io.github.mlehmoine.wrangler.agents.SessionModel> = emptyList(),
    val currentModel: String? = null,
    /** Effort levels the current model offers; empty when it has none (or before the agent reported them). */
    val efforts: List<io.github.mlehmoine.wrangler.agents.SessionModel> = emptyList(),
    val currentEffort: String? = null,
    val title: String? = null,
    val usage: AgentEvent.Usage? = null,
    val session: SessionState = SessionState.NotStarted,
    val turnStartedAt: Long? = null,
    val account: AgentEvent.Account? = null,
    /** Agent of the most recent session. */
    val agentId: String? = null,
    /** The task's last setup run (DESIGN §3.1 step 3), shown above the conversation. */
    val setup: ChatItem.ToolCard? = null,
    /** Claude Code's conversation in the task's terminal (observed mode, DESIGN §4.2.2), shown read-only below the chat's own. */
    val terminal: TerminalView? = null,
) {
    val pendingPermissions get() = items.filterIsInstance<ChatItem.PermissionCard>().filter { it.outcome == null }
}

/**
 * Pure, incremental reducer: event log → chat state. Streaming deltas update one AssistantMsg in place.
 * Feed it a whole history with [applyAll] or live events one at a time with [apply].
 */
/** A terminal session's conversation, read from its transcript. */
data class TerminalView(val sessionId: String, val items: List<ChatItem>, val live: Boolean)

/** [keyPrefix] keeps item keys apart when two reducers' items share one list (the chat and a terminal session). */
class ChatReducer(private val keyPrefix: String = "") {
    private val items = ArrayList<ChatItem>()
    private val toolIndex = HashMap<String, Int>()
    private val permissionIndex = HashMap<String, Int>()
    private var nextKey = 0
    private var state = ChatState()
    private var sessions = 0
    private val session = SessionState.Fold()
    private var setup: ChatItem.ToolCard? = null
    private var terminal: TerminalView? = null

    private fun key(prefix: String) = "$keyPrefix$prefix${nextKey++}"

    fun applyAll(es: List<AgentEvent>): ChatState { es.forEach(::applyOne); return snapshot() }

    fun apply(e: AgentEvent): ChatState { applyOne(e); return snapshot() }

    fun snapshot(): ChatState = state.copy(items = items.toList(), session = session.state, setup = setup, terminal = terminal)

    /** Not an agent event of this chat: a terminal session's conversation, or null to stop showing it. */
    fun setTerminal(view: TerminalView?): ChatState { terminal = view; return snapshot() }

    /** Not an agent event: setup runs before any session, and isn't in the session logs. */
    fun setSetup(card: ChatItem.ToolCard?): ChatState { setup = card; return snapshot() }

    private fun applyOne(e: AgentEvent) {
        session.add(e)
        when (e) {
            is AgentEvent.SessionStarted -> {
                sessions++
                // The previous session is over even if its end was never logged (the IDE was killed). Then forget its
                // ids, which are the agent's and unique only within a session.
                closeSession(e.t)
                toolIndex.clear(); permissionIndex.clear()
                state = state.copy(agentId = e.agentId)
                when {
                    e.resumed -> note(WranglerBundle.message("chatModel.note.sessionResumed"))
                    sessions > 1 -> note(WranglerBundle.message("chatModel.note.newSession"))
                }
            }
            is AgentEvent.SessionEnded -> {
                finishStreaming()
                closeSession(e.t)
                val text = when (e.reason) {
                    EndReason.STOPPED -> WranglerBundle.message("chatModel.note.agentStopped")
                    EndReason.EXITED -> WranglerBundle.message("chatModel.note.agentExited")
                    EndReason.FAILED -> (e.exitCode?.let { WranglerBundle.message("chatModel.note.agentFailedExit", it.toString()) } ?: WranglerBundle.message("chatModel.note.agentFailed")) +
                        (e.message?.let { ":\n$it" } ?: "")
                }
                note(text, error = e.reason == EndReason.FAILED)
                state = state.copy(turnStartedAt = null)
            }
            is AgentEvent.UserMessage -> { finishStreaming(); items += ChatItem.UserMsg(key("u"), e.text) }
            is AgentEvent.AssistantDelta -> {
                val i = items.indexOfLast { it is ChatItem.AssistantMsg && it.streaming }
                val last = items.lastOrNull()
                if (last is ChatItem.AssistantMsg && last.streaming && (e.messageId == null || last.messageId == e.messageId)) {
                    items[items.lastIndex] = last.copy(markdown = last.markdown + e.text)
                } else {
                    if (i >= 0) items[i] = (items[i] as ChatItem.AssistantMsg).copy(streaming = false)
                    items += ChatItem.AssistantMsg(key("a"), e.messageId, e.text, streaming = true)
                }
            }
            is AgentEvent.ThoughtDelta -> {
                val last = items.lastOrNull()
                if (last is ChatItem.Thought && last.messageId == e.messageId) items[items.lastIndex] = last.copy(text = last.text + e.text)
                else items += ChatItem.Thought(key("th"), e.messageId, e.text)
            }
            is AgentEvent.ToolCallStarted -> {
                val known = toolIndex[e.id]?.let { i -> (items[i] as? ChatItem.ToolCard)?.let { i to it } }
                if (known != null) {
                    // An update came first, or the id repeats: refresh that card rather than add another.
                    val (i, c) = known
                    items[i] = c.copy(kind = e.kind, title = e.title.ifBlank { c.title }, locations = e.locations.ifEmpty { c.locations },
                        parentId = c.parentId ?: e.parentId, subagent = c.subagent || e.subagent)
                    return
                }
                toolIndex[e.id] = items.size
                items += ChatItem.ToolCard(key("tc"), e.id, e.kind, e.title, e.status, e.locations, null, emptyList(), e.t, null,
                    parentId = e.parentId, subagent = e.subagent)
            }
            is AgentEvent.ToolCallUpdated -> {
                val i = toolIndex[e.id]
                val card = i?.let { items[it] as? ChatItem.ToolCard }
                if (card == null) {
                    toolIndex[e.id] = items.size
                    items += ChatItem.ToolCard(key("tc"), e.id, e.kind ?: "other", e.title ?: WranglerBundle.message("chatModel.tool.defaultTitle"), e.status ?: ToolStatus.IN_PROGRESS,
                        e.locations.orEmpty(), e.output?.let { Subagents.shownOutput(e.subagent == true, it) }, e.diffs.orEmpty(), e.t, if (e.status?.finished == true) e.t else null,
                        parentId = e.parentId, subagent = e.subagent == true)
                } else {
                    val status = e.status ?: card.status
                    items[i] = card.copy(
                        kind = e.kind ?: card.kind,
                        title = e.title?.takeIf { it.isNotBlank() } ?: card.title,
                        status = status,
                        locations = e.locations?.takeIf { it.isNotEmpty() } ?: card.locations,
                        output = e.output?.let { Subagents.shownOutput(card.subagent || e.subagent == true, it) } ?: card.output,
                        diffs = e.diffs ?: card.diffs,
                        finishedAt = card.finishedAt ?: if (status.finished) e.t else null,
                        parentId = card.parentId ?: e.parentId,
                        subagent = card.subagent || e.subagent == true,
                    )
                }
            }
            is AgentEvent.PlanUpdated -> state = state.copy(plan = e.items)
            is AgentEvent.PermissionRequested -> {
                permissionIndex[e.requestId] = items.size
                items += ChatItem.PermissionCard(key("p"), e.requestId, e.title, e.kind, e.options, e.diffs, e.detail, null)
            }
            is AgentEvent.PermissionResolved -> {
                val i = permissionIndex[e.requestId] ?: return
                val card = items[i] as? ChatItem.PermissionCard ?: return
                items[i] = card.copy(outcome = card.options.firstOrNull { it.id == e.optionId }?.name ?: WranglerBundle.message("chatModel.permission.cancelled"))
            }
            is AgentEvent.TurnStarted -> {
                if (e.autonomous) { finishStreaming(); note(WranglerBundle.message("chatModel.note.carriedOn")) }
                state = state.copy(turnStartedAt = e.t)
            }
            is AgentEvent.TurnEnded -> {
                finishStreaming()
                // Permission requests can't outlive their turn.
                cancelOpenPermissions()
                when (e.stopReason) {
                    "end_turn" -> {}
                    "cancelled" -> note(WranglerBundle.message("chatModel.note.interrupted"))
                    "error" -> {}
                    else -> note(WranglerBundle.message("chatModel.note.turnEnded", e.stopReason.replace('_', ' ')))
                }
                state = state.copy(turnStartedAt = null)
            }
            is AgentEvent.Usage -> state = state.copy(usage = e)
            is AgentEvent.ModeChanged -> state = state.copy(currentMode = e.currentModeId, modes = e.available ?: state.modes)
            is AgentEvent.ModelChanged -> state = state.copy(currentModel = e.currentModelId, models = e.available ?: state.models)
            is AgentEvent.EffortChanged -> state = state.copy(currentEffort = e.currentEffortId, efforts = e.available ?: state.efforts)
            is AgentEvent.TitleChanged -> state = state.copy(title = e.title)
            is AgentEvent.Error -> note(e.message, error = true)
            is AgentEvent.Note -> note(e.text)
            is AgentEvent.Account -> {
                state = state.copy(account = e)
                if (e.authenticated && !e.subscription) note(WranglerBundle.message("chatModel.note.notSubscription", e.label, e.kind), error = true)
            }
        }
    }

    /** Nothing from an ended session can still be answered or finish: questions are cancelled, running tools failed. */
    private fun closeSession(t: Long) {
        cancelOpenPermissions()
        toolIndex.values.forEach { i ->
            val c = items[i] as? ChatItem.ToolCard
            if (c != null && !c.status.finished) items[i] = c.copy(status = ToolStatus.FAILED, finishedAt = t)
        }
    }

    private fun cancelOpenPermissions() = permissionIndex.values.forEach { i ->
        val c = items[i] as? ChatItem.PermissionCard
        if (c != null && c.outcome == null) items[i] = c.copy(outcome = WranglerBundle.message("chatModel.permission.cancelled"))
    }

    private fun note(text: String, error: Boolean = false) { items += ChatItem.SystemNote(key("n"), text, error) }

    private fun finishStreaming() {
        for (i in items.indices.reversed()) {
            val m = items[i]
            if (m is ChatItem.AssistantMsg && m.streaming) { items[i] = m.copy(streaming = false); break }
        }
    }
}

/**
 * Claude Code's sub-agents in a chat: each one's Agent card, and the tool calls it made (cards whose
 * [ChatItem.ToolCard.parentId] is that card's id). Pure, for tests.
 */
object Subagents {
    /** What the chat shows at the top level, and each Agent card's sub-agent's tool calls, by the card's id. */
    data class Nested(val items: List<ChatItem>, val children: Map<String, List<ChatItem.ToolCard>>)

    /**
     * A sub-agent's calls go inside its Agent card; a call whose Agent card isn't in [items] stays where it is.
     *
     * Each Agent card comes out as its sub-agent's: running while any of its calls is (a sub-agent in the background,
     * whose Agent call returns as soon as it's launched), and timed to the last of them to finish.
     */
    fun nest(items: List<ChatItem>): Nested {
        val agentCards = items.filterIsInstance<ChatItem.ToolCard>().filter { it.subagent }.map { it.id }.toSet()
        if (agentCards.isEmpty()) return Nested(items, emptyMap())
        val raw = LinkedHashMap<String, MutableList<ChatItem.ToolCard>>()
        val top = items.filter { item ->
            val parent = (item as? ChatItem.ToolCard)?.parentId?.takeIf { it in agentCards } ?: return@filter true
            raw.getOrPut(parent) { mutableListOf() } += item as ChatItem.ToolCard
            false
        }
        val settled = HashMap<String, ChatItem.ToolCard>()
        fun settle(card: ChatItem.ToolCard, inProgress: Set<String> = emptySet()): ChatItem.ToolCard {
            if (!card.subagent || card.id in inProgress) return card
            settled[card.id]?.let { return it }
            val calls = raw[card.id].orEmpty().map { settle(it, inProgress + card.id) }
            val result = when {
                !card.status.finished -> card
                calls.any { !it.status.finished } -> card.copy(status = ToolStatus.IN_PROGRESS, finishedAt = null)
                else -> card.copy(finishedAt = (calls.mapNotNull { it.finishedAt } + listOfNotNull(card.finishedAt)).maxOrNull())
            }
            return result.also { settled[card.id] = it }
        }
        fun settleItem(item: ChatItem) = if (item is ChatItem.ToolCard) settle(item) else item
        return Nested(top.map(::settleItem), raw.mapValuesTo(LinkedHashMap()) { (_, calls) -> calls.map(::settle) })
    }

    /**
     * What an Agent card shows for its call's [output]. A sub-agent started in the background returns at once with
     * Claude Code's "Async agent launched" notice, metadata meant for the model (it carries the agent's id): the card
     * says it's running in the background instead.
     */
    fun shownOutput(subagent: Boolean, output: String): String =
        if (subagent && output.trimStart().startsWith(ASYNC_LAUNCHED)) WranglerBundle.message("chatModel.subagent.background")
        else output

    private const val ASYNC_LAUNCHED = "Async agent launched"

    /**
     * The sub-agents still at work: their Agent card hasn't finished, or one of their calls hasn't (a sub-agent in
     * the background, whose Agent call returns as soon as it's launched). Each with what it's doing now.
     */
    fun running(items: List<ChatItem>): List<io.github.mlehmoine.wrangler.agents.SubagentActivity> {
        val nested = nest(items)
        return items.filterIsInstance<ChatItem.ToolCard>().filter { it.subagent }.mapNotNull { card ->
            val calls = nested.children[card.id].orEmpty()
            val current = calls.lastOrNull { !it.status.finished }
            if (card.status.finished && current == null) null
            else io.github.mlehmoine.wrangler.agents.SubagentActivity(card.title, current?.title)
        }
    }
}
