package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import io.github.mlehmoine.wrangler.actions.WranglerActions
import io.github.mlehmoine.wrangler.git.StatusEntry
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskRemover
import io.github.mlehmoine.wrangler.tasks.TaskService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JComponent

/**
 * Remove a task (DESIGN §3.6). A dirty worktree can be committed as WIP, inspected, left alone, or —
 * after a second confirmation that lists what will be lost — removed with its changes discarded.
 */
class RemoveTaskFlow(private val project: Project, private val task: TaskRecord) {
    private val service = TaskService.getInstance(project)

    fun start() {
        service.scope.launch { run() }
    }

    private suspend fun run() {
        val repo = service.repoRoot() ?: return
        val remover = TaskRemover(repo, service.ops)
        val sessions = io.github.mlehmoine.wrangler.agents.SessionManager.getInstance(project)
        if (sessions.status(task.id).busy) {   // DESIGN §3.6 rule 3
            ui { Messages.showWarningDialog(project, "The agent is working in “${task.name}”. Interrupt or stop it before removing the task.", "Remove Task") }
            return
        }
        var check = withBackgroundProgress(project, "Checking “${task.name}” for uncommitted work") { remover.check(task) }
        var discard: Set<String>? = null

        val initial = check
        if (initial is TaskRemover.Check.Dirty) {
            when (ui { dirtyDialog(initial.files) }) {
                0 -> {
                    val committed = runCatching {
                        withBackgroundProgress(project, "Committing WIP") { remover.commitWip(task) }
                    }
                    committed.exceptionOrNull()?.let { e ->
                        ui { Messages.showErrorDialog(project, "Commit failed:\n${e.message}", "Remove Task") }
                        return
                    }
                    check = withBackgroundProgress(project, "Checking worktree") { remover.check(task) }
                    if (check is TaskRemover.Check.Dirty) {
                        ui { Messages.showErrorDialog(project, "The worktree still has changes after committing (a hook may have modified files).", "Remove Task") }
                        return
                    }
                }
                1 -> {
                    discard = initial.files.map { it.path }.toSet()
                    check = withBackgroundProgress(project, "Checking branch") { remover.branchCheck(task) }
                }
                2 -> { ui { WranglerActions.openInIde(project, task) }; return }
                else -> return
            }
        }

        val deleteBranch: Boolean = when (val c = check) {
            is TaskRemover.Check.RecordOnly -> {
                val ok = ui {
                    Messages.showOkCancelDialog(project,
                        "End task “${task.name}”? Wrangler touches no files and deletes no branch; the work stays in your checkout.",
                        "Finish Task", "Finish", "Cancel", null) == Messages.OK
                }
                if (ok && !agentStartedWorking(sessions)) {
                    sessions.stopNow(task.id)
                    ui { io.github.mlehmoine.wrangler.ui.chat.ChatFiles.closeEverywhere(task.id) }
                    service.forgetTask(task.id)
                }
                return
            }
            is TaskRemover.Check.Clean -> {
                val discarding = (initial as? TaskRemover.Check.Dirty)?.files?.takeIf { discard != null }
                ui { ConfirmDialog(c, discarding).let { if (it.showAndGet()) it.deleteBranch else null } } ?: return
            }
            is TaskRemover.Check.Missing -> {
                val ok = ui {
                    Messages.showOkCancelDialog(project, "The worktree directory is gone. Remove the task record and prune git's worktree metadata?",
                        "Remove Task", "Remove", "Cancel", null) == Messages.OK
                }
                if (!ok) return
                false
            }
            is TaskRemover.Check.Dirty -> return
        }

        // Only now that the user has confirmed: cancelling must leave the agent as it was.
        if (agentStartedWorking(sessions)) return
        sessions.stopNow(task.id)
        var runTeardown = true
        while (true) {
            val setup = SetupService.getInstance(project)
            val result = withBackgroundProgress(project, "Removing “${task.name}”") {
                remover.remove(task, deleteBranch, discard, if (runTeardown) ({ setup.runTeardown(task) }) else null)
            }
            when (result) {
                TaskRemover.Result.Removed -> { closeChat(); service.forgetTask(task.id); service.refreshGit(); return }
                is TaskRemover.Result.BranchKept -> {
                    closeChat(); service.forgetTask(task.id); service.refreshGit()
                    ui { Messages.showWarningDialog(project, "Worktree removed, but the branch was kept:\n${result.message}", "Remove Task") }
                    return
                }
                is TaskRemover.Result.TeardownFailed -> {
                    val choice = ui {
                        Messages.showDialog(project,
                            "The project's teardown script ${result.reason}.\n" +
                                "“Remove without teardown” doesn't touch your work; it only skips the project's cleanup.",
                            "Project Teardown", arrayOf("Retry Teardown", "Remove Without Teardown", "Cancel"), 0, Messages.getWarningIcon())
                    }
                    when (choice) { 0 -> {}; 1 -> runTeardown = false; else -> return }
                }
                is TaskRemover.Result.GitRefused -> {
                    ui { Messages.showErrorDialog(project, "git refused to remove the worktree:\n${result.message}\n\n${fileList(result.files)}", "Remove Task") }
                    return
                }
            }
        }
    }

    /** The agent may have been given work while the dialogs were open: don't kill that. */
    private suspend fun agentStartedWorking(sessions: io.github.mlehmoine.wrangler.agents.SessionManager): Boolean {
        if (!sessions.status(task.id).busy) return false
        ui { Messages.showWarningDialog(project, "The agent started working in “${task.name}”. Interrupt or stop it, then remove the task again.", "Remove Task") }
        return true
    }

    private fun dirtyDialog(files: List<StatusEntry>): Int = Messages.showDialog(
        project,
        "“${task.name}” has uncommitted work:\n\n${fileList(files)}\n\n" +
            "Commit WIP keeps everything on branch ${task.branch}. Discard deletes these changes for good.",
        "Uncommitted Work",
        arrayOf("Commit WIP and Remove", "Discard Changes and Remove…", "Open in IDE", "Cancel"), 3, Messages.getWarningIcon(),
    )

    private fun fileList(files: List<StatusEntry>): String {
        val shown = files.take(15).joinToString("\n") { "  ${if (it.untracked) "??" else "${it.index}${it.worktree}"} ${it.path}" }
        return if (files.size > 15) "$shown\n  … and ${files.size - 15} more" else shown
    }

    /** Confirms the removal; with [discarding], it's the second confirmation and lists the files that will be lost. */
    private inner class ConfirmDialog(
        private val check: TaskRemover.Check.Clean,
        private val discarding: List<StatusEntry>? = null,
    ) : DialogWrapper(project) {
        var deleteBranch = false
        init {
            title = if (discarding != null) "Discard Changes and Remove Task" else "Remove Task"
            setOKButtonText(if (discarding != null) "Discard and Remove" else "Remove")
            init()
        }
        override fun createCenterPanel(): JComponent = panel {
            row { label("Remove the worktree for “${task.name}”?") }
            row { comment(task.worktreePath) }
            discarding?.let { files ->
                row {
                    icon(com.intellij.icons.AllIcons.General.Warning)
                    label("${files.size} uncommitted ${if (files.size == 1) "change" else "changes"} will be permanently deleted. This can't be undone.").bold()
                }
                row { text(fileList(files).lines().joinToString("<br>") { com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(it.trim()) }) }
                row { comment("Committed work on ${task.branch.ifEmpty { "the detached HEAD" }} is not affected.") }
            }
            row {
                checkBox("Also delete branch ${task.branch}").bindSelected(::deleteBranch).enabled(check.canDeleteBranch)
            }
            check.branchReason?.let { row { comment(it) } }
        }
    }

    private suspend fun closeChat() = ui { io.github.mlehmoine.wrangler.ui.chat.ChatFiles.closeEverywhere(task.id) }

    private suspend fun <T> ui(block: () -> T): T = withContext(Dispatchers.EDT) { block() }
}
