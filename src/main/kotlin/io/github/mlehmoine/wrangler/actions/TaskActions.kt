package io.github.mlehmoine.wrangler.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import io.github.mlehmoine.wrangler.setup.ScriptContext
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.ui.WranglerDataKeys
import io.github.mlehmoine.wrangler.ui.WranglerViewState
import io.github.mlehmoine.wrangler.ui.NewTaskDialog
import io.github.mlehmoine.wrangler.ui.RemoveTaskFlow
import io.github.mlehmoine.wrangler.ui.TaskFilter
import io.github.mlehmoine.wrangler.ui.chat.ChatFiles
import io.github.mlehmoine.wrangler.agents.SessionManager
import com.intellij.openapi.application.EDT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files

/** Base for actions on the selected task(s). */
abstract class TaskAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    protected fun tasks(e: AnActionEvent): List<TaskRecord> = e.getData(WranglerDataKeys.TASKS).orEmpty()
    protected fun single(e: AnActionEvent): TaskRecord? = tasks(e).singleOrNull()
    protected open fun enabled(e: AnActionEvent): Boolean = single(e) != null
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && enabled(e)
    }
}

open class NewTaskAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        NewTaskDialog.show(e.project ?: return, e.getData(WranglerDataKeys.FOLDER)?.id)
    }
}

class NewTaskInFolderAction : NewTaskAction() {
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = e.getData(WranglerDataKeys.FOLDER) != null }
}

class OpenChatAction : TaskAction() {
    override fun actionPerformed(e: AnActionEvent) = ChatFiles.getInstance(e.project!!).open(single(e)!!)
}

class StopAgentAction : TaskAction() {
    override fun enabled(e: AnActionEvent) =
        single(e)?.let { SessionManager.getInstance(e.project!!).status(it.id).running } == true
    override fun actionPerformed(e: AnActionEvent) { SessionManager.getInstance(e.project!!).stop(single(e)!!.id) }
}

class OpenInIdeAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = single(e)?.mainCheckout == false
    override fun actionPerformed(e: AnActionEvent) = WranglerActions.openInIde(e.project!!, single(e)!!)
}

/** The worktree's uncommitted changes in the diff viewer, from any window (DESIGN §6.4). */
class ShowChangesAction : TaskAction() {
    override fun actionPerformed(e: AnActionEvent) =
        io.github.mlehmoine.wrangler.ui.WorktreeViews.showChanges(e.project!!, single(e)!!, io.github.mlehmoine.wrangler.git.CompareWith.Head)
}

/** Everything the task changed since its branch left the base: commits plus uncommitted work. */
class ShowBranchChangesAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = single(e)?.let { !it.mainCheckout && it.baseBranch.isNotBlank() } == true
    override fun actionPerformed(e: AnActionEvent) {
        val t = single(e)!!
        io.github.mlehmoine.wrangler.ui.WorktreeViews.showChanges(e.project!!, t, io.github.mlehmoine.wrangler.git.CompareWith.Base(t.baseBranch))
    }
}

/** The task's branch in a Git log tab. */
class ShowBranchHistoryAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = single(e)?.branch?.isNotBlank() == true
    override fun actionPerformed(e: AnActionEvent) = io.github.mlehmoine.wrangler.ui.WorktreeViews.showBranchHistory(e.project!!, single(e)!!)
}

class OpenTerminalAction : TaskAction() {
    override fun actionPerformed(e: AnActionEvent) = WranglerActions.openTerminal(e.project!!, single(e)!!)
}

class RenameTaskAction : TaskAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val t = single(e)!!
        val name = Messages.showInputDialog(e.project, WranglerBundle.message("taskActions.rename.prompt"), WranglerBundle.message("taskActions.rename.title"), null, t.name, null)
        if (!name.isNullOrBlank()) TaskService.getInstance(e.project!!).rename(t.id, name)
    }
}

class MoveToFolderAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = tasks(e).isNotEmpty()
    override fun actionPerformed(e: AnActionEvent) {
        val service = TaskService.getInstance(e.project!!)
        val ids = tasks(e).map { it.id }
        val group = DefaultActionGroup()
        group.add(DumbAwareAction.create(WranglerBundle.message("taskActions.moveToFolder.noFolder")) { service.moveTasksToFolder(ids, null) })
        service.model.value.folders.forEach { f -> group.add(DumbAwareAction.create(f.name) { service.moveTasksToFolder(ids, f.id) }) }
        JBPopupFactory.getInstance()
            .createActionGroupPopup(WranglerBundle.message("taskActions.moveToFolder.title"), group, e.dataContext, JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
            .showInBestPositionFor(e.dataContext)
    }
}

class RetrySetupAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = single(e)?.let { !it.mainCheckout && it.setup != SetupState.RUNNING } == true
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project!!
        val t = single(e)!!
        TaskService.getInstance(project).scope.launch { SetupService.getInstance(project).runSetup(t, explicit = true) }
    }
}

class ShowSetupLogAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = single(e)?.let { t ->
        Files.exists(SetupService.getInstance(e.project!!).logFile(t, ScriptContext.Event.SETUP))
    } == true
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project!!
        val log = SetupService.getInstance(project).logFile(single(e)!!, ScriptContext.Event.SETUP)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(log)?.let { FileEditorManager.getInstance(project).openFile(it, true) }
    }
}

class ArchiveTaskAction : TaskAction() {
    override fun enabled(e: AnActionEvent) = tasks(e).isNotEmpty()
    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.text = if (tasks(e).all { it.archived }) WranglerBundle.message("taskActions.archive.unarchive") else WranglerBundle.message("taskActions.archive.archive")
    }
    override fun actionPerformed(e: AnActionEvent) {
        val service = TaskService.getInstance(e.project!!)
        val sessions = SessionManager.getInstance(e.project!!)
        val unarchive = tasks(e).all { it.archived }
        if (unarchive) {
            for (t in tasks(e)) {
                // Re-checked by the service for each task: two archived main-checkout tasks can't both come back.
                try { service.setArchived(t.id, false) } catch (ex: IllegalStateException) {
                    val holder = service.model.value.mainCheckoutHolder
                    Messages.showWarningDialog(e.project, WranglerBundle.message("taskActions.unarchive.mainCheckoutBusy", holder?.name.toString(), t.name), WranglerBundle.message("taskActions.archive.unarchive"))
                }
            }
        } else {
            // Archive stops agents, but never while one is Working (DESIGN §3.6, §3.8).
            val busy = tasks(e).filter { sessions.status(it.id).busy }
            if (busy.isNotEmpty()) {
                Messages.showWarningDialog(e.project, WranglerBundle.message("taskActions.archive.busy", busy.first().name), WranglerBundle.message("taskActions.archive.archive"))
                return
            }
            tasks(e).forEach { sessions.stop(it.id); service.setArchived(it.id, true) }
        }
    }
}

class RemoveTaskAction : TaskAction() {
    override fun actionPerformed(e: AnActionEvent) = RemoveTaskFlow(e.project!!, single(e)!!).start()
}

class AdoptWorktreeAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = e.getData(WranglerDataKeys.UNMANAGED) != null }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val wt = e.getData(WranglerDataKeys.UNMANAGED) ?: return
        val service = TaskService.getInstance(project)
        // DESIGN §3.7: an adopted worktree never ran setup, so offer it, unchecked by default: the worktree may
        // already be set up by hand, and the script could overwrite that (an .env, say).
        val setup = service.repoRoot()?.let { service.setupCommand(service.config(it)) }
        val runSetup = if (setup == null) false else when (Messages.showDialog(project,
            WranglerBundle.message("taskActions.adopt.message", wt.path, setup.argv.joinToString(" ")),
            WranglerBundle.message("taskActions.adopt.title"),
            arrayOf(WranglerBundle.message("taskActions.adopt.runSetup"), WranglerBundle.message("taskActions.adopt.only"), WranglerBundle.message("taskActions.cancel")),
            1, Messages.getQuestionIcon())) {
            0 -> true
            1 -> false
            else -> return
        }
        service.scope.launch {
            val task = try {
                service.adopt(wt)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.EDT) { Messages.showErrorDialog(project, e.message ?: e.toString(), WranglerBundle.message("taskActions.adopt.failed")) }
                return@launch
            }
            if (runSetup) SetupService.getInstance(project).runSetup(task, explicit = true)
        }
    }
}

/**
 * Observed mode (DESIGN §4.2.2): agents you start in the task's worktree show in the task list. Claude Code reports
 * through hooks in the worktree's `.claude/settings.local.json`; other agents are found by their process.
 */
class WatchTerminalAgentAction : ToggleAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    private fun task(e: AnActionEvent) = e.getData(WranglerDataKeys.TASKS)?.singleOrNull()
    override fun update(e: AnActionEvent) {
        super.update(e)
        val project = e.project
        val task = task(e)
        e.presentation.isEnabledAndVisible = project != null && task != null && !task.mainCheckout && !task.archived
    }
    override fun isSelected(e: AnActionEvent) = task(e)?.observed == true
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val project = e.project ?: return
        val task = task(e) ?: return
        val ctx = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).context
        ctx.scope.launch {
            val result = runCatching { if (state) ctx.observed.enable(task) else ctx.observed.disable(task) }
            withContext(Dispatchers.EDT) {
                val error = result.exceptionOrNull()
                when {
                    error != null -> Messages.showErrorDialog(project, WranglerBundle.message("taskActions.watch.hooksFailed", io.github.mlehmoine.wrangler.agents.ClaudeHooks.SETTINGS, error.message.toString()), WranglerBundle.message("taskActions.watch.title"))
                    state -> com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
                        .createNotification(WranglerBundle.message("taskActions.watch.notification.title", com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(task.name)),
                            WranglerBundle.message("taskActions.watch.notification.body"), com.intellij.notification.NotificationType.INFORMATION)
                        .notify(project)
                }
            }
        }
    }
}

/**
 * Continue in Terminal (DESIGN §4.2.3): stops the chat's Claude Code and opens a terminal tab in the task's worktree
 * running `claude --resume <session>`. The terminal is watched (observed mode), so the task list keeps up.
 */
class ContinueInTerminalAction : TaskAction() {
    override fun enabled(e: AnActionEvent): Boolean {
        val t = single(e) ?: return false
        return !t.archived && t.sessionIds.isNotEmpty() && (t.agentId == null || t.agentId == io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.ID)
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val task = single(e) ?: return
        val ctx = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).context
        ctx.scope.launch {
            suspend fun fail(text: String) = withContext(Dispatchers.EDT) { Messages.showErrorDialog(project, text, WranglerBundle.message("taskActions.continue.title")) }
            val claude = io.github.mlehmoine.wrangler.agents.CommandAgent.resolve("claude")
                ?: return@launch fail(WranglerBundle.message("taskActions.continue.noClaude"))
            // The id comes from the agent and goes on a command line: only what a session id looks like.
            val id = task.sessionIds.last().takeIf { SESSION_ID.matches(it) } ?: return@launch fail(WranglerBundle.message("taskActions.continue.badSessionId"))
            if (io.github.mlehmoine.wrangler.agents.ClaudeSessions.transcript(id) == null)
                return@launch fail(WranglerBundle.message("taskActions.continue.noTranscript"))
            if (ctx.sessions.status(task.id).busy) {
                val stop = withContext(Dispatchers.EDT) {
                    Messages.showYesNoDialog(project, WranglerBundle.message("taskActions.continue.busy", task.name),
                        WranglerBundle.message("taskActions.continue.title"), WranglerBundle.message("taskActions.continue.stopAndContinue"),
                        WranglerBundle.message("taskActions.cancel"), Messages.getQuestionIcon()) == Messages.YES
                }
                if (!stop) return@launch
            }
            ctx.sessions.handOffToTerminal(task.id) ?: return@launch fail(WranglerBundle.message("taskActions.continue.noSession"))
            if (!task.mainCheckout && !task.observed) runCatching { ctx.observed.enable(task) }
            withContext(Dispatchers.EDT) {
                val exe = claude.toString()
                val line = if (com.intellij.openapi.util.SystemInfo.isWindows) "& '${exe.replace("'", "''")}' --resume $id"
                    else "'${exe.replace("'", "'\\''")}' --resume $id"
                @Suppress("DEPRECATION")
                org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
                    .createShellWidget(task.worktreePath, WranglerBundle.message("taskActions.continue.terminalTab", task.name), true, true)
                    .sendCommandToExecute(line)
            }
        }
    }
}

/**
 * Take Over in Chat (DESIGN §4.2.3): once Claude Code started in the task's terminal has exited, resumes its session in
 * the task's chat, history included.
 */
class TakeOverInChatAction : TaskAction() {
    override fun enabled(e: AnActionEvent): Boolean = single(e)?.let { it.observed && !it.archived } == true
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val task = single(e) ?: return
        val ctx = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).context
        val id = ctx.observed.endedSessionId(task.id)
        if (id == null) {
            Messages.showInfoMessage(project,
                if (ctx.observed.isLive(task.id)) WranglerBundle.message("taskActions.takeOver.stillRunning", ctx.observed.liveAgent(task.id).toString())
                else WranglerBundle.message("taskActions.takeOver.noSession"),
                WranglerBundle.message("taskActions.takeOver.title"))
            return
        }
        ctx.sessions.takeOver(task.id, id)
        ChatFiles.getInstance(project).open(task)
    }
}

/** DESIGN §3.6 rule 6: remove the tasks that are clean, stopped and merged, after confirming the list. */
class CleanupMergedAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && !inWorktreeWindow(e) && TaskService.getInstance(project).repoRoot() != null
    }
    override fun actionPerformed(e: AnActionEvent) { io.github.mlehmoine.wrangler.ui.CleanupFlow(e.project ?: return).start() }
}

class RefreshAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        val s = TaskService.getInstance(e.project ?: return)
        s.scope.launch { s.refreshGit() }
    }
}

/** A window opened on a worktree lists only that worktree's task, so folders and filters don't apply there. */
private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,128}")


private fun inWorktreeWindow(e: AnActionEvent) = e.project?.let { io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(it).scopedWorktree } != null

class FilterGroup : DefaultActionGroup() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isVisible = !inWorktreeWindow(e) }

    init {
        TaskFilter.entries.forEach { f ->
            add(object : ToggleAction(when (f) {
                TaskFilter.ACTIVE -> WranglerBundle.message("taskActions.filter.active")
                TaskFilter.ARCHIVED -> WranglerBundle.message("taskActions.filter.archived")
                TaskFilter.ALL -> WranglerBundle.message("taskActions.filter.all")
            }) {
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun isSelected(e: AnActionEvent) = e.project?.let { WranglerViewState.getInstance(it).filter.value == f } == true
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    e.project?.let { WranglerViewState.getInstance(it).filter.value = f }
                }
            })
        }
    }
}

// ---- Folders ---------------------------------------------------------------------------

class NewFolderAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = !inWorktreeWindow(e) }
    override fun actionPerformed(e: AnActionEvent) {
        val name = Messages.showInputDialog(e.project, WranglerBundle.message("taskActions.folderName"), WranglerBundle.message("taskActions.newFolder.title"), null)
        if (!name.isNullOrBlank()) TaskService.getInstance(e.project!!).createFolder(name)
    }
}

abstract class FolderAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = e.getData(WranglerDataKeys.FOLDER) != null }
}

class RenameFolderAction : FolderAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val f = e.getData(WranglerDataKeys.FOLDER) ?: return
        val name = Messages.showInputDialog(e.project, WranglerBundle.message("taskActions.folderName"), WranglerBundle.message("taskActions.renameFolder.title"), null, f.name, null)
        if (!name.isNullOrBlank()) TaskService.getInstance(e.project!!).renameFolder(f.id, name)
    }
}

class DeleteFolderAction : FolderAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val f = e.getData(WranglerDataKeys.FOLDER) ?: return
        val service = TaskService.getInstance(e.project!!)
        val n = service.model.value.tasks.count { it.folderId == f.id }
        val msg = if (n == 0) WranglerBundle.message("taskActions.deleteFolder.confirmEmpty", f.name)
        else WranglerBundle.message("taskActions.deleteFolder.confirm", f.name, n)
        if (Messages.showOkCancelDialog(e.project, msg, WranglerBundle.message("taskActions.deleteFolder.title"),
                WranglerBundle.message("taskActions.deleteFolder.delete"), WranglerBundle.message("taskActions.cancel"), null) == Messages.OK) service.deleteFolder(f.id)
    }
}

abstract class MoveFolderAction(private val delta: Int) : FolderAction() {
    override fun actionPerformed(e: AnActionEvent) {
        TaskService.getInstance(e.project!!).moveFolder(e.getData(WranglerDataKeys.FOLDER)?.id ?: return, delta)
    }
}

class MoveFolderUpAction : MoveFolderAction(-1)

class MoveFolderDownAction : MoveFolderAction(+1)
