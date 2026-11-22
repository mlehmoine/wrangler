package dev.fart.tasks

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.application.PathManager
import dev.fart.git.WorktreePaths
import dev.fart.git.changes
import dev.fart.repo.FartProject
import dev.fart.repo.LegacyFartState
import dev.fart.repo.RepoContext
import git4idea.repo.GitRepository
import java.nio.file.Files
import java.nio.file.Path
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Reconcile on project open, on VCS change events, and on a slow poll (DESIGN §3.4, §3.5). */
class FartStartupActivity : ProjectActivity {
    /**
     * Dev-only smoke check (runIde -Dfart.debug.openFirstChat=true): log what each window sees and open its task's
     * chat. From the main window it also runs Open in IDE, so the worktree window gets checked as well.
     */
    private fun debugOpenFirstChat(project: Project, service: TaskService) {
        val log = com.intellij.openapi.diagnostic.logger<FartStartupActivity>()
        service.scope.launch {
            delay(3_000)
            val scoped = FartProject.getInstance(project).scopedWorktree
            val visible = dev.fart.ui.TaskTreeModel.build(service.model.value, dev.fart.ui.TaskFilter.ACTIVE, scoped)
            log.warn("FART-DEBUG window=${project.name} scoped=$scoped repo=${service.repoRoot()} " +
                "tasks=${service.model.value.tasks.map { it.name }} visible=${visible.map { it.javaClass.simpleName }}")
            val task = service.model.value.tasks.firstOrNull { scoped == null || dev.fart.repo.RepoLocator.samePath(it.worktreePath, scoped) }
                ?: run { log.warn("FART-DEBUG no tasks"); return@launch }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                try {
                    dev.fart.ui.chat.ChatFiles.getInstance(project).open(task)
                    val editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                        .getEditors(dev.fart.ui.chat.ChatFiles.getInstance(project).file(task))
                    log.warn("FART-DEBUG chat opened: " + editors.joinToString { it.javaClass.simpleName })
                    // From the main window, also exercise Open in IDE so the worktree window gets checked too.
                    if (scoped == null && !task.mainCheckout) {
                        // Worktree views from the main window: branch history and the changes tab.
                        dev.fart.ui.WorktreeViews.showBranchHistory(project, task)
                        log.warn("FART-DEBUG branch history opened for ${task.branch}")
                        val changes = service.ops.changes(java.nio.file.Path.of(task.worktreePath), dev.fart.git.CompareWith.Head)
                        log.warn("FART-DEBUG uncommitted changes: ${dev.fart.ui.WorktreeViews.summary(changes.files)}")
                        dev.fart.ui.WorktreeViews.showChanges(project, task, dev.fart.git.CompareWith.Head)
                        com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Fart")?.show()
                        service.scope.launch {
                            delay(2_000)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                                val panel = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Fart")
                                    ?.contentManager?.contents?.firstOrNull()?.component as? dev.fart.ui.TaskTreePanel
                                log.warn("FART-DEBUG task list rows:\n" + (panel?.debugRows()?.joinToString("\n") ?: "(no panel)"))
                            }
                        }
                        val editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).allEditors
                            .filterIsInstance<dev.fart.ui.WorktreeChangesEditor>()
                        log.warn("FART-DEBUG changes tab opened: ${editors.size} editor(s)")
                        service.scope.launch {
                            delay(3_000)   // the tree builds asynchronously
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                                editors.forEach { log.warn("FART-DEBUG changes tab: ${it.shownChanges.size} change(s), ${it.treeRowCount} tree row(s), status '${it.statusText}'") }
                            }
                        }
                        dev.fart.actions.FartActions.openInIde(project, task)
                    }
                } catch (e: Throwable) {
                    log.warn("FART-DEBUG chat failed", e)
                }
            }
        }
    }

    override suspend fun execute(project: Project) {
        val window = FartProject.getInstance(project)   // created now so its dispose() runs when the window closes
        val ctx = window.context
        val service = ctx.tasks
        migrateLegacy(project, ctx)
        if (System.getProperty("fart.debug.openFirstChat") == "true") debugOpenFirstChat(project, service)
        if (service.repoRoot() == null) return
        // Git events come per window; the refresh itself is per repository.
        project.messageBus.connect(window.scope).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { service.requestRefresh() })
        service.startRefreshing()
    }

    /** Tasks used to live in each project's `.idea/fart.xml`, and logs under a per-project directory. */
    private fun migrateLegacy(project: Project, ctx: RepoContext) {
        val legacy = LegacyFartState.getInstance(project)
        val old = legacy.legacy
        if (old.tasks.isEmpty() && old.folders.isEmpty()) return
        ctx.tasks.importLegacy(old)
        val oldDir = Path.of(PathManager.getSystemPath(), "fart", WorktreePaths.shortHash(project.locationHash))
        runCatching { moveTree(oldDir, ctx.dataDir) }.onFailure { LOG.warn("Couldn't move Fart logs from $oldDir", it) }
        legacy.legacy = FartState()
        LOG.info("Moved ${old.tasks.size} Fart task(s) from ${project.name}'s .idea/fart.xml to the shared repository state")
    }

    /** Moves files from [from] into [to], never overwriting; directories are merged. */
    private fun moveTree(from: Path, to: Path) {
        if (!Files.isDirectory(from)) return
        Files.createDirectories(to)
        Files.list(from).use { it.toList() }.forEach { src ->
            val dst = to.resolve(src.fileName.toString())
            when {
                Files.isDirectory(src) -> moveTree(src, dst)
                !Files.exists(dst) -> Files.move(src, dst)
            }
        }
        runCatching { Files.deleteIfExists(from) }   // only succeeds once empty
    }

    companion object {
        private val LOG = com.intellij.openapi.diagnostic.logger<FartStartupActivity>()
    }
}
