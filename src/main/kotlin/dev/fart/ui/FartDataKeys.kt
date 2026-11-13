package dev.fart.ui

import com.intellij.openapi.actionSystem.DataKey
import dev.fart.git.WorktreeInfo
import dev.fart.tasks.FolderRecord
import dev.fart.tasks.TaskRecord

object FartDataKeys {
    val TASKS: DataKey<List<TaskRecord>> = DataKey.create("Fart.Tasks")
    val FOLDER: DataKey<FolderRecord> = DataKey.create("Fart.Folder")
    val UNMANAGED: DataKey<WorktreeInfo> = DataKey.create("Fart.UnmanagedWorktree")
}

enum class TaskFilter { ACTIVE, ARCHIVED, ALL }
