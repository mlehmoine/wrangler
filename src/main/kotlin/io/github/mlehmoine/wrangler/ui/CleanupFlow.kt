package io.github.mlehmoine.wrangler.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskRemover
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.ui.chat.ChatFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JComponent

/**
 * Bulk cleanup (DESIGN §3.6 rule 6): removes tasks whose worktree is clean, whose agent isn't running, and whose branch
 * is merged into its base, after you confirm the list. Never by age, never anything with uncommitted work; each removal
 * goes through the same safe steps as Remove Task.
 */
class CleanupFlow(private val project: Project) {
    private val service = TaskService.getInstance(project)
    private val sessions = SessionManager.getInstance(project)

    fun start() { service.scope.launch { run() } }

    private suspend fun run() {
        val repo = service.repoRoot() ?: return
        val remover = TaskRemover(repo, service.ops)
        val candidates = withBackgroundProgress(project, "Looking for merged tasks") {
            service.model.value.tasks
                .filter { it.worktreePath.isNotBlank() && !it.mainCheckout && !sessions.status(it.id).running }
                .filter { eligible(runCatching { remover.check(it) }.getOrNull()) }
        }
        if (candidates.isEmpty()) {
            ui { Messages.showInfoMessage(project, "No task is ready to clean up. Cleanup only removes tasks whose worktree is clean, " +
                "whose agent isn't running, and whose branch is merged into its base.", "Clean Up Merged Tasks") }
            return
        }
        val dialog = ui { ConfirmDialog(candidates).takeIf { it.showAndGet() } } ?: return
        val chosen = candidates.filter { it.id in dialog.selected }
        if (chosen.isEmpty()) return

        val setup = SetupService.getInstance(project)
        val removed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        withBackgroundProgress(project, "Removing merged tasks") {
            for (task in chosen) {
                // Re-checked: the agent may have started, or files changed, while the dialog was open.
                if (sessions.status(task.id).running) { skipped += "${task.name}: its agent is running"; continue }
                when (val result = remover.remove(task, dialog.deleteBranches, null) { setup.runTeardown(task) }) {
                    TaskRemover.Result.Removed -> { forget(task); removed += task.name }
                    is TaskRemover.Result.BranchKept -> { forget(task); removed += task.name; skipped += "${task.name}: branch kept (${result.message})" }
                    is TaskRemover.Result.TeardownFailed -> skipped += "${task.name}: the teardown script ${result.reason}"
                    is TaskRemover.Result.GitRefused -> skipped += "${task.name}: ${result.message}"
                }
            }
        }
        service.refreshGit()
        val text = buildString {
            append("Removed ${removed.size} task(s)")
            if (removed.isNotEmpty()) append(": ").append(removed.joinToString(", "))
            append(".")
            if (skipped.isNotEmpty()) append("\nNot removed: ").append(skipped.joinToString("; "))
        }
        NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            .createNotification("Clean up merged tasks", StringUtil.escapeXmlEntities(text).replace("\n", "<br>"),
                if (skipped.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING)
            .notify(project)
    }

    private suspend fun forget(task: TaskRecord) {
        ui { ChatFiles.closeEverywhere(task.id) }
        service.forgetTask(task.id)
    }

    private inner class ConfirmDialog(private val tasks: List<TaskRecord>) : DialogWrapper(project) {
        val selected = tasks.map { it.id }.toMutableSet()
        var deleteBranches = false
        init {
            title = "Clean Up Merged Tasks"
            setOKButtonText("Remove")
            init()
        }
        override fun createCenterPanel(): JComponent = panel {
            row { label("These tasks are clean, stopped, and merged into their base. Remove their worktrees?") }
            for (t in tasks) row {
                checkBox(t.name).bindSelected({ t.id in selected }, { if (it) selected += t.id else selected -= t.id })
                comment("${t.branch} → ${t.baseBranch}")
            }
            row {
                checkBox("Also delete their branches (all merged)").bindSelected(::deleteBranches)
            }.topGap(com.intellij.ui.dsl.builder.TopGap.SMALL)
        }
    }

    private suspend fun <T> ui(block: () -> T): T = withContext(Dispatchers.EDT) { block() }

    companion object {
        /** Clean and merged: what [TaskRemover.check] says about a worktree that cleanup may take. */
        fun eligible(check: TaskRemover.Check?): Boolean = check is TaskRemover.Check.Clean && check.canDeleteBranch
    }
}
