package io.github.mlehmoine.wrangler.actions

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.tasks.TaskService
import kotlinx.coroutines.launch
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.nio.file.Files
import java.nio.file.Path
import com.intellij.openapi.vfs.LocalFileSystem

object WranglerActions {
    /**
     * Open in IDE (DESIGN §6.4): focus the worktree's window if open, else open it as a project in a new window.
     * Never attaches the worktree to the primary project.
     */
    fun openInIde(project: Project, task: TaskRecord) {
        if (task.mainCheckout) return
        val path = Path.of(task.worktreePath)
        if (!Files.isDirectory(path)) {
            Messages.showErrorDialog(project, WranglerBundle.message("wranglerActions.openInIde.missing", path.toString()), WranglerBundle.message("wranglerActions.openInIde.title"))
            return
        }
        val real = path.toRealPath()
        ProjectManager.getInstance().openProjects.firstOrNull { p ->
            p.basePath?.let { runCatching { Path.of(it).toRealPath() == real }.getOrDefault(false) } == true
        }?.let {
            ProjectUtil.focusProjectWindow(it, true)
            return
        }
        TaskService.getInstance(project).scope.launch {
            ProjectUtil.openOrImportAsync(real, OpenProjectTask { forceOpenInNewFrame = true; projectToClose = null })
        }
    }

    fun openTerminal(project: Project, task: TaskRecord) {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(task.worktreePath)) ?: return
        // Deprecated but public. Its replacement (TerminalToolWindowTabsManager) is @Experimental and lives in the
        // separate intellij.terminal.frontend module, which would need its own <dependencies> entry.
        @Suppress("DEPRECATION")
        TerminalToolWindowManager.getInstance(project).openTerminalIn(dir)
    }
}
