package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.actionSystem.DataKey
import io.github.mlehmoine.wrangler.git.WorktreeInfo
import io.github.mlehmoine.wrangler.tasks.FolderRecord
import io.github.mlehmoine.wrangler.tasks.TaskRecord

object WranglerDataKeys {
    val TASKS: DataKey<List<TaskRecord>> = DataKey.create("Wrangler.Tasks")
    val FOLDER: DataKey<FolderRecord> = DataKey.create("Wrangler.Folder")
    val UNMANAGED: DataKey<WorktreeInfo> = DataKey.create("Wrangler.UnmanagedWorktree")
}

enum class TaskFilter { ACTIVE, ARCHIVED, ALL }
