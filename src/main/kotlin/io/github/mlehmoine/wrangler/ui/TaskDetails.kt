package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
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
            task.archived -> DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.archived"))
            agent?.processOnly == true -> DetailLine(DetailLine.Kind.AGENT, agent.activity ?: WranglerBundle.message("taskDetails.terminalAgentRunning"))
            state is SessionState.AwaitingPermission ->
                DetailLine(DetailLine.Kind.WAITING, WranglerBundle.message("agentStatus.waitingForApproval",
                    agent.activity?.removePrefix(approvalPrefix()) ?: WranglerBundle.message("taskDetails.aPermissionRequest")))
            state is SessionState.Ended && state.reason == io.github.mlehmoine.wrangler.agents.EndReason.FAILED ->
                DetailLine(DetailLine.Kind.WAITING,
                    agent.error?.let { WranglerBundle.message("taskDetails.agentFailedWithError", it) } ?: WranglerBundle.message("taskDetails.agentFailed"))
            task.setup == SetupState.FAILED -> DetailLine(DetailLine.Kind.WAITING, WranglerBundle.message("taskDetails.setupFailed"))
            task.setup == SetupState.RUNNING -> DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.setupRunning"))
            state is SessionState.Starting -> DetailLine(DetailLine.Kind.AGENT, agent.activity ?: WranglerBundle.message("taskDetails.starting"))
            status == TaskStatus.STALLED -> DetailLine(DetailLine.Kind.WAITING,
                elapsed(now - (agent?.lastEventAt ?: now)).let { quiet ->
                    agent?.activity?.let { WranglerBundle.message("taskDetails.stalledWithActivity", quiet, it) } ?: WranglerBundle.message("taskDetails.stalled", quiet)
                })
            state is SessionState.Working -> DetailLine(DetailLine.Kind.AGENT,
                (agent.activity ?: WranglerBundle.message("taskDetails.thinking")) + (agent.turnStartedAt?.let { " · " + elapsed(now - it) } ?: ""))
            status == TaskStatus.DONE_UNREAD -> DetailLine(DetailLine.Kind.WAITING,
                WranglerBundle.message("taskDetails.finishedUnread", ago(agent?.lastTurnEndedAt, now)))
            state is SessionState.Idle -> DetailLine(DetailLine.Kind.WAITING,
                WranglerBundle.message("taskDetails.idle") + (agent.lastTurnEndedAt?.let { " · " + WranglerBundle.message("taskDetails.lastTurn", ago(it, now)) } ?: ""))
            state is SessionState.Ended -> DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.agentStopped"))
            task.sessionIds.isNotEmpty() -> DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.agentNotRunning"))
            else -> DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.noAgent"))
        }

        if (agent?.observed == true && !agent.processOnly && state?.running == true)
            lines += DetailLine(DetailLine.Kind.AGENT, WranglerBundle.message("taskDetails.inTerminal", agent.terminalAgent ?: WranglerBundle.message("taskDetails.agent")))

        // Its sub-agents at work, each with what it's doing; a long list is cut short.
        if (!task.archived) agent?.subagents?.let { subs ->
            subs.take(MAX_SUBAGENT_LINES).forEach { s ->
                lines += DetailLine(DetailLine.Kind.SUBAGENT, WranglerBundle.message("taskDetails.subagent", s.title) + (s.activity?.let { " · $it" } ?: ""))
            }
            if (subs.size > MAX_SUBAGENT_LINES) lines += DetailLine(DetailLine.Kind.SUBAGENT, WranglerBundle.message("taskDetails.moreSubagents", subs.size - MAX_SUBAGENT_LINES))
        }

        agent?.plan?.let { p ->
            lines += DetailLine(DetailLine.Kind.PLAN,
                if (p.done == p.total) WranglerBundle.message("taskDetails.planDone", p.total.toString())
                else WranglerBundle.message("taskDetails.plan", p.done.toString(), p.total.toString()) + (p.current?.let { " · $it" } ?: ""))
        }

        // Its last words matter when it's waiting on you.
        if (state is SessionState.Idle || status == TaskStatus.DONE_UNREAD) agent?.lastReply?.let { lines += DetailLine(DetailLine.Kind.REPLY, WranglerBundle.message("taskDetails.reply", it)) }

        model.git[task.id]?.let { g ->
            val parts = mutableListOf(task.branch.ifEmpty { WranglerBundle.message("taskDetails.git.detached") })
            val changed = g.status?.entries?.size ?: 0
            parts += if (changed > 0) WranglerBundle.message("taskDetails.git.uncommitted", changed.toString()) else WranglerBundle.message("taskDetails.git.clean")
            g.vsBase?.let { ab ->
                if (ab.ahead > 0) parts += WranglerBundle.message("taskDetails.git.ahead", ab.ahead.toString())
                if (ab.behind > 0) parts += WranglerBundle.message("taskDetails.git.behind", ab.behind.toString(), task.baseBranch)
            }
            lines += DetailLine(DetailLine.Kind.GIT, parts.joinToString(" · "))
            g.warnings.forEach { lines += DetailLine(DetailLine.Kind.WARNING, it) }
        }
        return lines
    }

    private const val MAX_SUBAGENT_LINES = 3

    /** How an agent's activity starts while it waits for a permission answer ("Waiting for approval: …"). */
    internal fun approvalPrefix(): String = WranglerBundle.message("agentStatus.waitingForApproval", "")

    internal fun elapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> WranglerBundle.message("taskDetails.elapsed.seconds", s.toString())
            s < 3600 -> WranglerBundle.message("taskDetails.elapsed.minutes", (s / 60).toString(), (s % 60).toString())
            else -> WranglerBundle.message("taskDetails.elapsed.hours", (s / 3600).toString(), (s % 3600 / 60).toString())
        }
    }

    private fun ago(t: Long?, now: Long): String {
        if (t == null || t <= 0) return WranglerBundle.message("taskDetails.earlier")
        // TaskTreeModel.ago(1, 1) is its "just now", in whatever language it's in.
        return TaskTreeModel.ago(t, now).let { if (it == TaskTreeModel.ago(1, 1)) it else WranglerBundle.message("taskDetails.ago", it) }
    }
}
