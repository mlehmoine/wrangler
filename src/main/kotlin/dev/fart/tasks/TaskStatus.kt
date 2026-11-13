package dev.fart.tasks

import dev.fart.git.AheadBehind
import dev.fart.git.WorkingTreeStatus

/** Live, non-persisted git facts about a task (DESIGN §3.4, §3.5). */
data class TaskGitInfo(
    val status: WorkingTreeStatus? = null,
    val vsBase: AheadBehind? = null,
    val warnings: List<String> = emptyList(),
)

/** Indicator in the list (DESIGN §5.2). Ordered from most to least urgent. M1 has no agents yet. */
enum class TaskStatus(val label: String) {
    NEEDS_YOU("Needs you"),
    SETUP_FAILED("Setup failed"),
    SETTING_UP("Setting up"),
    WARNING("Warning"),
    NO_AGENT("No agent"),
    ARCHIVED("Archived");

    companion object {
        fun of(task: TaskRecord, git: TaskGitInfo?): TaskStatus = when {
            task.archived -> ARCHIVED
            task.setup == SetupState.FAILED -> SETUP_FAILED
            task.setup == SetupState.RUNNING -> SETTING_UP
            !git?.warnings.isNullOrEmpty() -> WARNING
            else -> NO_AGENT
        }

        fun mostUrgent(statuses: Collection<TaskStatus>): TaskStatus? = statuses.minByOrNull { it.ordinal }
    }
}
