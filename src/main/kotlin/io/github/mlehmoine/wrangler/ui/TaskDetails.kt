package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskStatus

/** One row of a task's status details in the task list. */
data class DetailLine(val kind: Kind, val text: String) {
    enum class Kind { AGENT, SUBAGENT, WAITING, PLAN, REPLY, GIT, WARNING }
}

/**
 * The status summary under a task (its caret shows or hides it): what the agent is doing or waiting on,
 * plan progress, its last reply when it's waiting for you, and the worktree's git state. Pure, for tests.
 */
object TaskDetails {
    fun lines(task: TaskRecord, model: WranglerModel, now: Long = System.currentTimeMillis()): List<DetailLine> {
        val agent = model.agents[task.id]
        val status = model.status(task)
        val lines = mutableListOf<DetailLine>()

        // What it's doing, or what it's waiting on.
        val state = agent?.state
        lines += when {
            task.archived -> DetailLine(DetailLine.Kind.AGENT, "Archived")
            agent?.processOnly == true -> DetailLine(DetailLine.Kind.AGENT, agent.activity ?: "An agent is running in the terminal")
            state is SessionState.AwaitingPermission ->
                DetailLine(DetailLine.Kind.WAITING, "Waiting for your approval: " + (agent.activity?.removePrefix("Waiting for you: ") ?: "a permission request"))
            state is SessionState.Ended && state.reason == io.github.mlehmoine.wrangler.agents.EndReason.FAILED ->
                DetailLine(DetailLine.Kind.WAITING, "Agent failed" + (agent.error?.let { ": $it" } ?: "") + ". Send a message to restart it.")
            task.setup == SetupState.FAILED -> DetailLine(DetailLine.Kind.WAITING, "Setup failed: see Show Setup Log, or Retry Setup")
            task.setup == SetupState.RUNNING -> DetailLine(DetailLine.Kind.AGENT, "Running the setup script")
            state is SessionState.Starting -> DetailLine(DetailLine.Kind.AGENT, agent.activity ?: "Starting the agent")
            status == TaskStatus.STALLED -> DetailLine(DetailLine.Kind.WAITING,
                "No activity for " + elapsed(now - (agent?.lastEventAt ?: now)) + (agent?.activity?.let { " · last: $it" } ?: "") +
                    ". It may be stuck: check the chat, or Stop it.")
            state is SessionState.Working -> DetailLine(DetailLine.Kind.AGENT,
                (agent.activity ?: "Thinking") + (agent.turnStartedAt?.let { " · " + elapsed(now - it) } ?: ""))
            status == TaskStatus.DONE_UNREAD -> DetailLine(DetailLine.Kind.WAITING,
                "Finished " + ago(agent?.lastTurnEndedAt, now) + ": waiting for your reply (unread)")
            state is SessionState.Idle -> DetailLine(DetailLine.Kind.WAITING,
                "Waiting for your next message" + (agent.lastTurnEndedAt?.let { " · last turn " + ago(it, now) } ?: ""))
            state is SessionState.Ended -> DetailLine(DetailLine.Kind.AGENT, "Agent stopped. Send a message to resume.")
            task.sessionIds.isNotEmpty() -> DetailLine(DetailLine.Kind.AGENT, "Agent not running. Send a message to resume.")
            else -> DetailLine(DetailLine.Kind.AGENT, "No agent yet. Open the chat to start one.")
        }

        if (agent?.observed == true && !agent.processOnly && state?.running == true)
            lines += DetailLine(DetailLine.Kind.AGENT, "${agent.terminalAgent ?: "Agent"} in the terminal")

        // Its sub-agents at work, each with what it's doing; a long list is cut short.
        if (!task.archived) agent?.subagents?.let { subs ->
            subs.take(MAX_SUBAGENT_LINES).forEach { s ->
                lines += DetailLine(DetailLine.Kind.SUBAGENT, "Sub-agent: ${s.title}" + (s.activity?.let { " · $it" } ?: ""))
            }
            if (subs.size > MAX_SUBAGENT_LINES) lines += DetailLine(DetailLine.Kind.SUBAGENT, "… and ${subs.size - MAX_SUBAGENT_LINES} more sub-agents")
        }

        agent?.plan?.let { p ->
            lines += DetailLine(DetailLine.Kind.PLAN,
                if (p.done == p.total) "Plan done (${p.total}/${p.total})"
                else "Plan ${p.done}/${p.total}" + (p.current?.let { " · $it" } ?: ""))
        }

        // Its last words matter when it's waiting on you.
        if (state is SessionState.Idle || status == TaskStatus.DONE_UNREAD) agent?.lastReply?.let { lines += DetailLine(DetailLine.Kind.REPLY, "“$it”") }

        model.git[task.id]?.let { g ->
            val parts = mutableListOf(task.branch.ifEmpty { "(detached)" })
            val changed = g.status?.entries?.size ?: 0
            parts += if (changed > 0) "$changed uncommitted" else "clean"
            g.vsBase?.let { ab ->
                if (ab.ahead > 0) parts += "${ab.ahead} ahead"
                if (ab.behind > 0) parts += "${ab.behind} behind ${task.baseBranch}"
            }
            lines += DetailLine(DetailLine.Kind.GIT, parts.joinToString(" · "))
            g.warnings.forEach { lines += DetailLine(DetailLine.Kind.WARNING, it) }
        }
        return lines
    }

    private const val MAX_SUBAGENT_LINES = 3

    internal fun elapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${s % 3600 / 60}m"
        }
    }

    private fun ago(t: Long?, now: Long): String {
        if (t == null || t <= 0) return "earlier"
        return TaskTreeModel.ago(t, now).let { if (it == "just now") it else "$it ago" }
    }
}
