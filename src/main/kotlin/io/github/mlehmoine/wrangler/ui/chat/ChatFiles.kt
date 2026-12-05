package io.github.mlehmoine.wrangler.ui.chat

import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import java.util.concurrent.ConcurrentHashMap

/** The virtual file behind a task's chat editor tab (DESIGN §6.2). One instance per task, so reopening focuses the tab. */
class ChatVirtualFile(val taskId: String, name: String) : LightVirtualFile(name, PlainTextFileType.INSTANCE, "") {
    init { isWritable = false }
    override fun getPath(): String = "wrangler-chat://$taskId"
    override fun toString() = "ChatVirtualFile($taskId)"
}

@Service(Service.Level.PROJECT)
class ChatFiles(private val project: Project) {
    private val files = ConcurrentHashMap<String, ChatVirtualFile>()

    fun file(task: TaskRecord): ChatVirtualFile = files.computeIfAbsent(task.id) { ChatVirtualFile(task.id, task.name) }

    /** Opens (or focuses) the task's chat tab in the primary project's editor area. */
    fun open(task: TaskRecord, focus: Boolean = true) {
        FileEditorManager.getInstance(project).openFile(file(task), focus, true)
        TaskService.getInstance(project).markRead(task.id)
    }

    /** Refresh tab titles and icons after a rename or status change. */
    fun updatePresentation(taskId: String) {
        val f = files[taskId] ?: return
        val manager = FileEditorManagerEx.getInstanceEx(project)
        if (manager.isFileOpen(f)) manager.updateFilePresentation(f)
    }

    fun close(taskId: String) {
        files.remove(taskId)?.let { FileEditorManager.getInstance(project).closeFile(it) }
    }

    companion object {
        fun getInstance(project: Project): ChatFiles = project.getService(ChatFiles::class.java)

        /** A task's chat can be open in several windows of its repository (main checkout and worktree). */
        fun closeEverywhere(taskId: String) = com.intellij.openapi.project.ProjectManager.getInstance().openProjects
            .filter { !it.isDisposed }.forEach { getInstance(it).close(taskId) }
    }
}
