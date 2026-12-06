package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.git.WorktreeInfo
import io.github.mlehmoine.wrangler.repo.RepoLocator
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.tasks.FolderRecord
import io.github.mlehmoine.wrangler.tasks.TaskRecord

/** UI-free tree structure for the tool window (DESIGN §6.1). */
sealed interface TreeItem {
    data class Folder(val folder: FolderRecord, val tasks: List<TaskRecord>) : TreeItem
    data class Task(val task: TaskRecord) : TreeItem
    data class Unmanaged(val worktrees: List<WorktreeInfo>) : TreeItem
    data class UnmanagedWorktree(val worktree: WorktreeInfo) : TreeItem
    /** A row of a task's status details, under the task (its caret shows or hides them). */
    data class Detail(val task: TaskRecord, val index: Int, val line: DetailLine) : TreeItem
}

object TaskTreeModel {
    /**
     * Folders in manual order first (empty ones stay visible), then ungrouped tasks; tasks sorted by recency.
     * In *Archived*, only folders that contain archived tasks are shown.
     *
     * With [scopedWorktree] (a window opened on a linked worktree) only that worktree's task is listed, flat;
     * if no task tracks the worktree yet, the worktree itself is listed as unmanaged so it can be adopted.
     */
    fun build(model: WranglerModel, filter: TaskFilter, scopedWorktree: String? = null): List<TreeItem> {
        fun visible(t: TaskRecord) = when (filter) {
            TaskFilter.ACTIVE -> !t.archived
            TaskFilter.ARCHIVED -> t.archived
            TaskFilter.ALL -> true
        }
        if (scopedWorktree != null) {
            val own = model.tasks.filter { RepoLocator.samePath(it.worktreePath, scopedWorktree) }
            if (own.isNotEmpty()) return own.sortedBy { it.archived }.map { TreeItem.Task(it) }
            val wt = model.unmanaged.filter { RepoLocator.samePath(it.path, scopedWorktree) }
            return if (wt.isEmpty()) emptyList() else listOf(TreeItem.Unmanaged(wt))
        }
        val tasks = model.tasks.filter(::visible).sortedByDescending { it.lastUpdated }
        val folderIds = model.folders.map { it.id }.toSet()
        val byFolder = tasks.groupBy { it.folderId?.takeIf { id -> id in folderIds } }
        val result = mutableListOf<TreeItem>()
        for (f in model.folders) {
            val children = byFolder[f.id].orEmpty()
            if (filter == TaskFilter.ARCHIVED && children.isEmpty()) continue
            result += TreeItem.Folder(f, children)
        }
        byFolder[null].orEmpty().mapTo(result) { TreeItem.Task(it) }
        if (filter != TaskFilter.ARCHIVED && model.unmanaged.isNotEmpty()) result += TreeItem.Unmanaged(model.unmanaged)
        return result
    }

    fun ago(millis: Long, now: Long = System.currentTimeMillis()): String {
        val s = (now - millis) / 1000
        return when {
            millis <= 0 -> ""
            s < 60 -> WranglerBundle.message("taskTreeModel.ago.justNow")
            s < 3600 -> WranglerBundle.message("taskTreeModel.ago.minutes", (s / 60).toString())
            s < 86_400 -> WranglerBundle.message("taskTreeModel.ago.hours", (s / 3600).toString())
            else -> WranglerBundle.message("taskTreeModel.ago.days", (s / 86_400).toString())
        }
    }
}
