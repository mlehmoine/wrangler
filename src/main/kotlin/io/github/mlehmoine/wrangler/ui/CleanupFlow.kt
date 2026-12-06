package io.github.mlehmoine.wrangler.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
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
import io.github.mlehmoine.wrangler.ui.RemoveTaskFlow.Companion.ui
import kotlinx.coroutines.launch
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
                .filter { it.worktreePath.isNotBlank() && !it.mainCheckout && !sessions.status(it.id).running && RemoveTaskFlow.blocker(project, it) == null }
                .filter { eligible(runCatching { remover.check(it) }.getOrNull(), runCatching { service.ops.branchMoved(repo, it.branch) }.getOrDefault(false)) }
        }
        if (candidates.isEmpty()) {
            ui { Messages.showInfoMessage(project, "No task is ready to clean up. Cleanup only removes tasks whose worktree is clean, " +
                "whose agent is not running, and whose branch is merged into its base.", "Clean Up Merged Tasks") }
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
                // Marked first, so no agent starts once the checks below have passed.
                if (!service.beginRemoval(task.id)) { skipped += "${task.name}: already being removed"; continue }
                try {
                    if (sessions.status(task.id).running) { skipped += "${task.name}: its agent is running"; continue }
                    RemoveTaskFlow.blocker(project, task)?.let { skipped += it; continue }
                    // Waits for a start that was under way when the task was marked (it got past the mark's check).
                    sessions.stopNow(task.id)
                    // Forgotten before the mark is cleared: nothing may start in a worktree that's gone.
                    when (val result = remover.remove(task, dialog.deleteBranches, null) { setup.runTeardown(task) }) {
                        TaskRemover.Result.Removed -> { RemoveTaskFlow.forget(project, task); removed += task.name }
                        is TaskRemover.Result.BranchKept -> { RemoveTaskFlow.forget(project, task); removed += task.name; skipped += "${task.name}: branch kept (${result.message})" }
                        is TaskRemover.Result.TeardownFailed -> skipped += "${task.name}: the teardown script ${result.reason}"
                        is TaskRemover.Result.GitRefused -> skipped += "${task.name}: ${result.message}"
                        is TaskRemover.Result.Changed -> skipped += "${task.name}: ${result.message}"
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { skipped += "${task.name}: ${e.message}" }
                finally { service.endRemoval(task.id) }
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


    companion object {
        /**
         * Clean and merged, and the branch was committed on ([branchMoved]): a branch nobody committed on is "merged"
         * into its base too, but it's a task that hasn't started, not finished work.
         */
        fun eligible(check: TaskRemover.Check?, branchMoved: Boolean): Boolean =
            branchMoved && check is TaskRemover.Check.Clean && check.canDeleteBranch
    }
}
