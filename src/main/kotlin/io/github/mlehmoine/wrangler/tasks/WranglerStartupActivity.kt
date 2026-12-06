package io.github.mlehmoine.wrangler.tasks

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import io.github.mlehmoine.wrangler.git.changes
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.WranglerBundle
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Reconcile on project open, on VCS change events, and on a slow poll (DESIGN §3.4, §3.5). */
class WranglerStartupActivity : ProjectActivity {
    /**
     * Dev-only smoke check (runIde -Dwrangler.debug.openFirstChat=true): log what each window sees and open its task's
     * chat. From the main window it also runs Open in IDE, so the worktree window gets checked as well.
     */
    private fun debugOpenFirstChat(project: Project, service: TaskService) {
        val log = com.intellij.openapi.diagnostic.logger<WranglerStartupActivity>()
        service.scope.launch {
            delay(3_000)
            val scoped = WranglerProject.getInstance(project).scopedWorktree
            val visible = io.github.mlehmoine.wrangler.ui.TaskTreeModel.build(service.model.value, io.github.mlehmoine.wrangler.ui.TaskFilter.ACTIVE, scoped)
            log.warn("WRANGLER-DEBUG window=${project.name} scoped=$scoped repo=${service.repoRoot()} " +
                "tasks=${service.model.value.tasks.map { it.name }} visible=${visible.map { it.javaClass.simpleName }}")
            val task = service.model.value.tasks.firstOrNull { scoped == null || io.github.mlehmoine.wrangler.repo.RepoLocator.samePath(it.worktreePath, scoped) }
                ?: run { log.warn("WRANGLER-DEBUG no tasks"); return@launch }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                try {
                    io.github.mlehmoine.wrangler.ui.chat.ChatFiles.getInstance(project).open(task)
                    val editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                        .getEditors(io.github.mlehmoine.wrangler.ui.chat.ChatFiles.getInstance(project).file(task))
                    log.warn("WRANGLER-DEBUG chat opened: " + editors.joinToString { it.javaClass.simpleName })
                    // From the main window, also exercise Open in IDE so the worktree window gets checked too.
                    if (scoped == null && !task.mainCheckout) {
                        // Worktree views from the main window: branch history and the changes tab.
                        io.github.mlehmoine.wrangler.ui.WorktreeViews.showBranchHistory(project, task)
                        log.warn("WRANGLER-DEBUG branch history opened for ${task.branch}")
                        val changes = service.ops.changes(java.nio.file.Path.of(task.worktreePath), io.github.mlehmoine.wrangler.git.CompareWith.Head)
                        log.warn("WRANGLER-DEBUG uncommitted changes: ${io.github.mlehmoine.wrangler.ui.WorktreeViews.summary(changes.files)}")
                        io.github.mlehmoine.wrangler.ui.WorktreeViews.showChanges(project, task, io.github.mlehmoine.wrangler.git.CompareWith.Head)
                        com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Wrangler")?.show()
                        service.scope.launch {
                            delay(2_000)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                                val panel = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Wrangler")
                                    ?.contentManager?.contents?.firstOrNull()?.component as? io.github.mlehmoine.wrangler.ui.TaskTreePanel
                                log.warn("WRANGLER-DEBUG task list rows:\n" + (panel?.debugRows()?.joinToString("\n") ?: "(no panel)"))
                            }
                        }
                        val editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).allEditors
                            .filterIsInstance<io.github.mlehmoine.wrangler.ui.WorktreeChangesEditor>()
                        log.warn("WRANGLER-DEBUG changes tab opened: ${editors.size} editor(s)")
                        service.scope.launch {
                            delay(3_000)   // the tree builds asynchronously
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                                editors.forEach { log.warn("WRANGLER-DEBUG changes tab: ${it.shownChanges.size} change(s), ${it.treeRowCount} tree row(s), status '${it.statusText}'") }
                            }
                        }
                        io.github.mlehmoine.wrangler.actions.WranglerActions.openInIde(project, task)
                    }
                } catch (e: Throwable) {
                    log.warn("WRANGLER-DEBUG chat failed", e)
                }
            }
        }
    }

    override suspend fun execute(project: Project) {
        val window = WranglerProject.getInstance(project)   // created now so its dispose() runs when the window closes
        val ctx = window.context
        val service = ctx.tasks
        tellAboutFart(project)
        if (System.getProperty("wrangler.debug.openFirstChat") == "true") debugOpenFirstChat(project, service)
        if (service.repoRoot() == null) return
        ctx.attention.start()
        ctx.observed.start()
        // Git events come per window; the refresh itself is per repository.
        project.messageBus.connect(window.scope).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { service.requestRefresh() })
        service.startRefreshing()
    }

    /**
     * After the import from Fart (FartImport), say what came across, once. While Fart is still enabled, say so on
     * every IDE start: both plugins would manage, and could remove, the same worktrees.
     */
    private fun tellAboutFart(project: Project) {
        val repos = io.github.mlehmoine.wrangler.repo.WranglerRepos.getInstance()
        val imported = synchronized(repos) { repos.fartImport.also { repos.fartImport = null } }
        val fartOn = io.github.mlehmoine.wrangler.repo.FartImport.fartEnabled() && !fartWarned.getAndSet(true)
        if (imported == null && !fartOn) return
        val text = buildString {
            if (imported != null) append(WranglerBundle.message("wranglerStartupActivity.fartImported", imported.tasks.toString()))
            if (fartOn) {
                if (isNotEmpty()) append(" ")
                append(WranglerBundle.message("wranglerStartupActivity.fartStillEnabled"))
            }
        }
        com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            .createNotification(WranglerBundle.message("wranglerStartupActivity.notification.title"), text,
                if (fartOn) com.intellij.notification.NotificationType.WARNING else com.intellij.notification.NotificationType.INFORMATION)
            .apply {
                // The fix: disable or uninstall Fart, in Settings → Plugins.
                if (fartOn) addAction(com.intellij.notification.NotificationAction.createSimpleExpiring(WranglerBundle.message("wranglerStartupActivity.action.plugins")) {
                    com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, "Plugins")
                })
            }
            .notify(project)
    }

    companion object {
        private val fartWarned = java.util.concurrent.atomic.AtomicBoolean()
    }
}
