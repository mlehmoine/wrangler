package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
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
        val candidates = withBackgroundProgress(project, WranglerBundle.message("cleanupFlow.progress.looking")) {
            service.model.value.tasks
                .filter { it.worktreePath.isNotBlank() && !it.mainCheckout && !sessions.status(it.id).running && RemoveTaskFlow.blocker(project, it) == null }
                .filter { eligible(runCatching { remover.check(it) }.getOrNull(), runCatching { service.ops.branchMoved(repo, it.branch) }.getOrDefault(false)) }
        }
        if (candidates.isEmpty()) {
            ui { Messages.showInfoMessage(project, WranglerBundle.message("cleanupFlow.nothing"), WranglerBundle.message("cleanupFlow.title")) }
            return
        }
        val dialog = ui { ConfirmDialog(candidates).takeIf { it.showAndGet() } } ?: return
        val chosen = candidates.filter { it.id in dialog.selected }
        if (chosen.isEmpty()) return

        val setup = SetupService.getInstance(project)
        val removed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        withBackgroundProgress(project, WranglerBundle.message("cleanupFlow.progress.removing")) {
            for (task in chosen) {
                // Re-checked: the agent may have started, or files changed, while the dialog was open.
                // Marked first, so no agent starts once the checks below have passed.
                if (!service.beginRemoval(task.id)) { skipped += WranglerBundle.message("cleanupFlow.skipped.alreadyRemoving", task.name); continue }
                try {
                    if (sessions.status(task.id).running) { skipped += WranglerBundle.message("cleanupFlow.skipped.agentRunning", task.name); continue }
                    RemoveTaskFlow.blocker(project, task)?.let { skipped += it; continue }
                    // Waits for a start that was under way when the task was marked (it got past the mark's check).
                    sessions.stopNow(task.id)
                    // Forgotten before the mark is cleared: nothing may start in a worktree that's gone.
                    when (val result = remover.remove(task, dialog.deleteBranches, null) { setup.runTeardown(task) }) {
                        TaskRemover.Result.Removed -> { RemoveTaskFlow.forget(project, task); removed += task.name }
                        is TaskRemover.Result.BranchKept -> { RemoveTaskFlow.forget(project, task); removed += task.name; skipped += WranglerBundle.message("cleanupFlow.skipped.branchKept", task.name, result.message) }
                        is TaskRemover.Result.TeardownFailed -> skipped += WranglerBundle.message("cleanupFlow.skipped.teardownFailed", task.name, result.reason)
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
            append(WranglerBundle.message("cleanupFlow.removed", removed.size))
            if (removed.isNotEmpty()) append(": ").append(removed.joinToString(", "))
            append(".")
            if (skipped.isNotEmpty()) append("\n").append(WranglerBundle.message("cleanupFlow.notRemoved", skipped.joinToString("; ")))
        }
        NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            .createNotification(WranglerBundle.message("cleanupFlow.notification.title"), StringUtil.escapeXmlEntities(text).replace("\n", "<br>"),
                if (skipped.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING)
            .notify(project)
    }

    private inner class ConfirmDialog(private val tasks: List<TaskRecord>) : DialogWrapper(project) {
        val selected = tasks.map { it.id }.toMutableSet()
        var deleteBranches = false
        init {
            title = WranglerBundle.message("cleanupFlow.title")
            setOKButtonText(WranglerBundle.message("cleanupFlow.remove"))
            init()
        }
        override fun createCenterPanel(): JComponent = panel {
            row { label(WranglerBundle.message("cleanupFlow.confirm.message")) }
            for (t in tasks) row {
                checkBox(t.name).bindSelected({ t.id in selected }, { if (it) selected += t.id else selected -= t.id })
                comment("${t.branch} → ${t.baseBranch}")
            }
            row {
                checkBox(WranglerBundle.message("cleanupFlow.confirm.deleteBranches")).bindSelected(::deleteBranches)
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
