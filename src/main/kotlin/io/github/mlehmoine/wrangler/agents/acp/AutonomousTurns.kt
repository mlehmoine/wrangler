package io.github.mlehmoine.wrangler.agents.acp

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.ToolStatus

/**
 * Turns the agent takes on its own, outside any prompt: Claude Code wakes up when a command it left running in the
 * background finishes (or a watch fires) and carries on, after the prompt that started it has already returned.
 *
 * Its first output opens a turn ([AgentEvent.TurnStarted] with `autonomous`); the turn's cost report closes it:
 * claude-agent-acp ends every turn with a `usage_update` that carries `cost`. Should that never come, [quiet]
 * closes the turn once nothing has happened for a while and no tool call is still running.
 *
 * Every call emits under one lock, so the turn's start, its output and its end reach the session in order.
 */
internal class AutonomousTurns(private val emit: (AgentEvent) -> Unit) {
    private var prompts = 0
    private var open = false
    private val running = mutableSetOf<String>()

    /** A prompt (or a replay of the history) is starting: its output is its own turn's. An open turn ends here. */
    @Synchronized fun promptStarted() {
        prompts++
        open = false
        running.clear()
    }

    /** The prompt is over: emits [end] (its turn's end, if any) before anything that follows. */
    @Synchronized fun promptEnded(end: AgentEvent? = null) {
        end?.let(emit)
        if (prompts > 0) prompts--
    }

    /**
     * Emits [events], mapped from one `session/update` of type [kind]; when no prompt is running, opens a turn for
     * output and ends it after [endsTurn] (the turn's cost report). Returns whether a turn is open afterwards.
     */
    @Synchronized fun update(kind: String?, events: List<AgentEvent>, endsTurn: Boolean): Boolean {
        if (prompts > 0) { events.forEach(emit); return false }
        if (!open && kind in OUTPUT) { open = true; emit(AgentEvent.TurnStarted(autonomous = true)) }
        events.forEach { e ->
            if (open) track(e)
            emit(e)
        }
        if (open && endsTurn) close()
        return open
    }

    /** A permission request outside a prompt: the agent is at work, so it opens a turn too. */
    @Synchronized fun permission(e: AgentEvent) = update(PERMISSION, listOf(e), endsTurn = false)

    /** Ends the open turn unless a tool call is still running; returns false while one is (keep watching). */
    @Synchronized fun quiet(): Boolean {
        if (!open || prompts > 0) return true
        if (running.isNotEmpty()) return false
        close()
        return true
    }

    private fun close() {
        open = false
        running.clear()
        emit(AgentEvent.TurnEnded("end_turn"))
    }

    private fun track(e: AgentEvent) {
        when (e) {
            is AgentEvent.ToolCallStarted -> if (e.status.live) running += e.id else running -= e.id
            is AgentEvent.ToolCallUpdated -> e.status?.let { if (it.live) running += e.id else running -= e.id }
            else -> {}
        }
    }

    private val ToolStatus.live get() = this == ToolStatus.PENDING || this == ToolStatus.IN_PROGRESS

    companion object {
        private const val PERMISSION = "request_permission"
        /** The updates that mean the agent is at work; usage, titles and the like don't. */
        private val OUTPUT = setOf("agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan", PERMISSION)
        /** How long a turn stays open with nothing happening, should its cost report never come. */
        const val QUIET_MS = 60_000L
    }
}
