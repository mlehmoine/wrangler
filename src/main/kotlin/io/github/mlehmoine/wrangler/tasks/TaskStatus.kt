package io.github.mlehmoine.wrangler.tasks

import io.github.mlehmoine.wrangler.agents.AgentStatus
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.git.AheadBehind
import io.github.mlehmoine.wrangler.git.WorkingTreeStatus

/** Live, non-persisted git facts about a task (DESIGN §3.4, §3.5). */
data class TaskGitInfo(
    val status: WorkingTreeStatus? = null,
    val vsBase: AheadBehind? = null,
    val warnings: List<String> = emptyList(),
)

/** Indicator in the list (DESIGN §5.2). Ordered from most to least urgent. */
enum class TaskStatus(val label: String) {
    NEEDS_YOU("Needs attention"),
    SETUP_FAILED("Setup failed"),
    STALLED("Stalled"),
    DONE_UNREAD("Done, unread"),
    WORKING("Working"),
    SETTING_UP("Setting up"),
    WARNING("Warning"),
    IDLE("Idle"),
    NO_AGENT("No agent"),
    ARCHIVED("Archived");

    companion object {
        fun of(task: TaskRecord, git: TaskGitInfo?, agent: AgentStatus? = null): TaskStatus {
            val s = agent?.state
            return when {
                task.archived -> ARCHIVED
                s is SessionState.AwaitingPermission -> NEEDS_YOU
                s is SessionState.Ended && s.reason == EndReason.FAILED -> NEEDS_YOU
                task.setup == SetupState.FAILED -> SETUP_FAILED
                s is SessionState.Working && agent.stalled -> STALLED
                s is SessionState.Idle && (agent.lastTurnEndedAt ?: 0) > task.lastRead -> DONE_UNREAD
                s != null && s.busy -> WORKING
                task.setup == SetupState.RUNNING -> SETTING_UP
                !git?.warnings.isNullOrEmpty() -> WARNING
                s is SessionState.Idle || task.sessionIds.isNotEmpty() -> IDLE
                else -> NO_AGENT
            }
        }

        fun mostUrgent(statuses: Collection<TaskStatus>): TaskStatus? = statuses.minByOrNull { it.ordinal }
    }
}
