package dev.fart.tasks

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.fart.agents.AgentStatus
import dev.fart.git.BranchTemplate
import dev.fart.git.GitCli
import dev.fart.git.WorktreeInfo
import dev.fart.git.WorktreeOps
import dev.fart.repo.FartProject
import dev.fart.repo.RepoContext
import dev.fart.repo.RepoLocator
import dev.fart.setup.FartConfig
import dev.fart.setup.ScriptCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Immutable snapshot the UI observes (DESIGN §8: UI only observes). */
data class FartModel(
    val repoRoot: Path? = null,
    val tasks: List<TaskRecord> = emptyList(),
    val folders: List<FolderRecord> = emptyList(),
    val git: Map<String, TaskGitInfo> = emptyMap(),
    /** Worktrees of this repo not tracked by Fart (DESIGN §3.4); adoptable. */
    val unmanaged: List<WorktreeInfo> = emptyList(),
    /** Live agent status per task id (not persisted). */
    val agents: Map<String, AgentStatus> = emptyMap(),
) {
    fun task(id: String) = tasks.firstOrNull { it.id == id }
    fun status(task: TaskRecord) = TaskStatus.of(task, git[task.id], agents[task.id])
    val mainCheckoutHolder get() = tasks.firstOrNull { it.mainCheckout && !it.archived }
}

data class CreateTaskRequest(
    val naming: TaskNaming,
    val branch: String,
    /** False = "Use existing branch" (DESIGN §3.3) or main checkout on its current branch. */
    val createBranch: Boolean,
    val baseBranch: String,
    /** Null for a main-checkout task. */
    val worktreePath: Path?,
    val folderId: String?,
    val agentId: String? = null,
    /** Set to adopt this worktree as-is instead of creating one (DESIGN §3.4); [worktreePath] is its path. */
    val existingWorktree: WorktreeInfo? = null,
)

/**
 * Tasks and folders of one repository (DESIGN §3, §6.1), shared by every window opened on it: the main
 * checkout and its worktrees (see [RepoContext]). Persisted app-wide by [dev.fart.repo.FartRepos].
 */
class TaskService internal constructor(private val ctx: RepoContext) {
    private val state: FartState = ctx.state
    private val _model = MutableStateFlow(FartModel(repoRoot = ctx.mainRoot))
    val model: StateFlow<FartModel> = _model.asStateFlow()

    /** Lives as long as any window of the repository is open. */
    val scope: CoroutineScope get() = ctx.scope

    val ops = WorktreeOps(GitCli())

    init { publish() }

    // ---- Repository & config ------------------------------------------------------------

    /** The main checkout (shared by all worktrees), or null outside a git repository. */
    fun repoRoot(): Path? = ctx.mainRoot

    fun config(repo: Path): FartConfig = runCatching { FartConfig.load(repo) }.getOrElse {
        LOG.warn("Ignoring invalid ${FartConfig.FILE_NAME}: ${it.message}")
        FartConfig.EMPTY
    }

    fun settings(): FartState = state

    /** Later wins: built-in default → `.fart.json` → personal setting (DESIGN §3.3). */
    fun branchTemplate(config: FartConfig): String =
        state.branchTemplateOverride?.takeIf { it.isNotBlank() } ?: config.branchTemplate ?: BranchTemplate.DEFAULT

    suspend fun userName(repo: Path): String? = state.userTokenOverride?.takeIf { it.isNotBlank() } ?: ops.userName(repo)

    /** Personal override → `.fart.json` → the repository's default branch (main/master) → current branch. */
    suspend fun defaultBaseBranch(repo: Path, config: FartConfig): String =
        state.baseBranchOverride?.takeIf { it.isNotBlank() } ?: config.baseBranch
            ?: ops.defaultBranch(repo) ?: ops.currentBranch(repo) ?: "HEAD"

    fun setupCommand(config: FartConfig): ScriptCommand? =
        state.setupScriptOverride?.takeIf { it.isNotBlank() }?.let { ScriptCommand(listOf(it)) } ?: config.setup

    fun teardownCommand(config: FartConfig): ScriptCommand? =
        state.teardownScriptOverride?.takeIf { it.isNotBlank() }?.let { ScriptCommand(listOf(it)) } ?: config.teardown

    fun taskDir(taskId: String): Path = ctx.dataDir.resolve(taskId)

    // ---- Task lifecycle ------------------------------------------------------------------

    suspend fun createTask(req: CreateTaskRequest): TaskRecord {
        val repo = requireNotNull(repoRoot()) { "Project is not a git repository" }
        val isMain = req.worktreePath == null
        if (isMain) check(_model.value.mainCheckoutHolder == null) { "Another task is using the main checkout" }

        val existing = req.existingWorktree
        if (existing != null) {
            // Re-check: the worktree may have been removed or adopted since the dialog opened.
            val current = unmanagedWorktrees(repo).firstOrNull { normalize(it.path) == normalize(existing.path) }
                ?: throw IllegalStateException("${existing.path} is no longer an unmanaged worktree of this repository.")
            check(!current.prunable) { "${existing.path} is missing on disk (git reports it as prunable)." }
        } else if (isMain) {
            if (req.createBranch) GitCli().run(repo, "switch", "-c", req.branch).orThrow()
        } else {
            ops.fetchBaseIfRemote(repo, req.baseBranch)
            if (!ops.hasCommits(repo))
                throw IllegalStateException("This repository has no commits yet, so there is nothing to branch from. Make a first commit, then try again.")
            val startPoint = if (req.createBranch) req.baseBranch else req.branch
            if (!ops.resolvesToCommit(repo, startPoint))
                throw IllegalStateException(
                    if (req.createBranch) "Base branch “${req.baseBranch}” doesn't exist. Choose another base under Options."
                    else "Branch “${req.branch}” doesn't exist."
                )
            Files.createDirectories(req.worktreePath.parent)
            ops.addWorktree(repo, req.worktreePath, req.branch, req.baseBranch, req.createBranch)
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(req.worktreePath.parent)
        }

        val task = TaskRecord().apply {
            id = newTaskId()
            name = req.naming.name
            slug = req.naming.slug
            ticketId = req.naming.ticket?.id
            ticketUrl = req.naming.ticket?.url
            worktreePath = (req.worktreePath ?: repo).toString()
            branch = req.branch
            baseBranch = req.baseBranch
            folderId = req.folderId
            agentId = req.agentId
            mainCheckout = isMain
            adopted = existing != null
            lastUpdated = System.currentTimeMillis()
            lastRead = lastUpdated
            taskNumber = if (isMain) 0 else TaskNumbers.next(state.tasks.filter { !it.mainCheckout }.map { it.taskNumber })
            // Adopted worktrees never ran setup under Fart, so teardown won't run for them either (§3.7).
            setup = if (isMain) SetupState.SKIPPED else SetupState.NONE
        }
        mutate {
            state.tasks += task
            state.lastFolderId = req.folderId
            if (req.agentId != null) state.lastAgentId = req.agentId
        }
        scope.launch { refreshGit() }
        return task
    }

    fun updateTask(id: String, touch: Boolean = true, block: TaskRecord.() -> Unit) = mutate {
        state.tasks.firstOrNull { it.id == id }?.let {
            it.block()
            if (touch) it.lastUpdated = System.currentTimeMillis()
        }
    }

    fun setAgentStatus(taskId: String, status: AgentStatus) {
        _model.update { it.copy(agents = it.agents + (taskId to status)) }
    }

    /** Opening/focusing a task's chat marks it read ("Done, unread" → "Idle"). */
    fun markRead(id: String) = updateTask(id, touch = false) { lastRead = System.currentTimeMillis() }

    fun rename(id: String, newName: String) = updateTask(id) { name = newName.trim() }

    fun setArchived(id: String, archived: Boolean) = updateTask(id) {
        this.archived = archived
    }

    fun forgetTask(id: String) = mutate { state.tasks.removeAll { it.id == id } }

    /** Adopts a worktree created outside Fart (DESIGN §3.4). Never moves it. */
    suspend fun adopt(wt: WorktreeInfo): TaskRecord {
        val repo = requireNotNull(repoRoot())
        val config = config(repo)
        val dirName = Path.of(wt.path).fileName.toString()
        val task = TaskRecord().apply {
            id = newTaskId()
            name = wt.branch ?: dirName
            slug = Slug.of(dirName)
            worktreePath = wt.path
            branch = wt.branch.orEmpty()
            baseBranch = defaultBaseBranch(repo, config)
            adopted = true
            lastUpdated = System.currentTimeMillis()
            lastRead = lastUpdated
            taskNumber = TaskNumbers.next(state.tasks.filter { !it.mainCheckout }.map { it.taskNumber })
        }
        mutate { state.tasks += task }
        refreshGit()
        return task
    }

    // ---- Folders (DESIGN §6.1) ----------------------------------------------------------

    fun createFolder(name: String): FolderRecord {
        val f = FolderRecord().apply { id = "f_" + UUID.randomUUID().toString().take(8); this.name = name.trim() }
        mutate { state.folders.add(0, f) }   // new folders go at the top
        return f
    }

    fun renameFolder(id: String, name: String) = mutate { state.folders.firstOrNull { it.id == id }?.name = name.trim() }

    /** Never touches tasks: they move to ungrouped. */
    fun deleteFolder(id: String) = mutate {
        state.folders.removeAll { it.id == id }
        state.tasks.filter { it.folderId == id }.forEach { it.folderId = null }
        if (state.lastFolderId == id) state.lastFolderId = null
    }

    fun moveFolder(id: String, delta: Int) = mutate {
        val i = state.folders.indexOfFirst { it.id == id }
        val j = i + delta
        if (i >= 0 && j in state.folders.indices) state.folders.add(j, state.folders.removeAt(i))
    }

    fun setFolderExpanded(id: String, expanded: Boolean) = mutate {
        state.folders.firstOrNull { it.id == id }?.expanded = expanded
    }

    /** Filing doesn't count as an "update" for recency sort. */
    fun moveTasksToFolder(taskIds: Collection<String>, folderId: String?) = mutate {
        state.tasks.filter { it.id in taskIds }.forEach { it.folderId = folderId }
    }

    // ---- Reconciliation & git status (DESIGN §3.4, §3.5) --------------------------------

    private val refreshTicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val refreshing = AtomicBoolean(false)

    /** Asks for a (debounced) git refresh; called on VCS events from any window of the repository. */
    fun requestRefresh() { refreshTicks.tryEmit(Unit) }

    /** Starts the debounced refresh loop and the slow poll, once per repository. */
    @OptIn(FlowPreview::class)
    fun startRefreshing() {
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch { refreshTicks.debounce(500.milliseconds).collect { refreshGit() } }
        scope.launch {
            while (true) {
                requestRefresh()
                delay(1.minutes)
            }
        }
    }

    suspend fun refreshGit() {
        val repo = repoRoot() ?: return
        val worktrees = runCatching { ops.listWorktrees(repo) }.getOrElse {
            LOG.warn("git worktree list failed", it); return
        }
        val byPath = worktrees.associateBy { normalize(it.path) }
        val tasks = synchronized(this) { state.tasks.map { it.copy() } }
        val gitInfo = mutableMapOf<String, TaskGitInfo>()
        for (task in tasks.filter { !it.archived }) {
            val warnings = mutableListOf<String>()
            val wt = byPath[normalize(task.worktreePath)]
            val dirExists = Files.isDirectory(Path.of(task.worktreePath))
            if (!task.mainCheckout) {
                when {
                    !dirExists -> warnings += "Worktree directory is missing"
                    wt == null -> warnings += "Not registered as a git worktree"
                }
                if (wt?.locked == true) warnings += "Worktree is locked" + (wt.lockedReason?.let { ": $it" } ?: "")
                if (wt?.prunable == true) warnings += "Worktree is prunable"
                if (wt != null && wt.branch != task.branch) {
                    warnings += if (wt.branch == null) "HEAD is detached (expected ${task.branch})"
                    else "Branch changed: ${task.branch} → ${wt.branch}"
                }
            } else {
                val current = ops.currentBranch(repo)
                if (current != task.branch) warnings += "Branch changed: ${task.branch} → ${current ?: "detached"}"
            }
            val status = if (dirExists) runCatching { ops.status(Path.of(task.worktreePath)) }.getOrNull() else null
            val ab = if (dirExists && task.branch.isNotBlank() && task.baseBranch.isNotBlank())
                ops.aheadBehind(repo, task.branch, task.baseBranch) else null
            gitInfo[task.id] = TaskGitInfo(status, ab, warnings)
        }
        val unmanaged = unmanaged(repo, worktrees, tasks)
        _model.update { it.copy(git = gitInfo, unmanaged = unmanaged) }
    }

    /** Worktrees of [repo] that no task (archived included) tracks, excluding the main checkout. Fresh from git. */
    suspend fun unmanagedWorktrees(repo: Path): List<WorktreeInfo> =
        unmanaged(repo, ops.listWorktrees(repo), synchronized(this) { state.tasks.map { it.copy() } })

    private fun unmanaged(repo: Path, worktrees: List<WorktreeInfo>, tasks: List<TaskRecord>): List<WorktreeInfo> {
        val tracked = tasks.map { normalize(it.worktreePath) }.toSet()
        val repoNorm = normalize(repo.toString())
        return worktrees.filter { !it.bare && normalize(it.path) !in tracked && normalize(it.path) != repoNorm }
    }

    // ---- Migration from per-project storage ---------------------------------------------

    /**
     * Merges tasks that were stored per project (`.idea/fart.xml`, before tasks were shared per repository)
     * into this repository's state. Ids already present win. Returns true if anything was imported.
     */
    fun importLegacy(legacy: FartState): Boolean {
        var changed = false
        mutate {
            val ids = state.tasks.map { it.id }.toSet()
            legacy.tasks.filter { it.id !in ids }.forEach { state.tasks += it.copy(); changed = true }
            val folderIds = state.folders.map { it.id }.toSet()
            legacy.folders.filter { it.id !in folderIds }.forEach { state.folders += it; changed = true }
            if (state.lastFolderId == null) state.lastFolderId = legacy.lastFolderId
            if (state.lastAgentId == null) state.lastAgentId = legacy.lastAgentId
            if (state.branchTemplateOverride == null) state.branchTemplateOverride = legacy.branchTemplateOverride
            if (state.userTokenOverride == null) state.userTokenOverride = legacy.userTokenOverride
            if (state.baseBranchOverride == null) state.baseBranchOverride = legacy.baseBranchOverride
            if (state.setupScriptOverride == null) state.setupScriptOverride = legacy.setupScriptOverride
            if (state.teardownScriptOverride == null) state.teardownScriptOverride = legacy.teardownScriptOverride
            state.approvedScripts += legacy.approvedScripts
        }
        return changed
    }

    // ---- Internals -----------------------------------------------------------------------

    private fun mutate(block: () -> Unit) {
        synchronized(this) { block() }
        publish()
    }

    private fun publish() {
        val snapshot = synchronized(this) {
            state.tasks.map { it.copy() } to state.folders.map { f ->
                FolderRecord().also { it.id = f.id; it.name = f.name; it.expanded = f.expanded }
            }
        }
        _model.update { it.copy(tasks = snapshot.first, folders = snapshot.second) }
    }

    private fun normalize(p: String): String = RepoLocator.norm(p)

    private fun newTaskId() = "t_" + UUID.randomUUID().toString().replace("-", "").take(6)

    companion object {
        private val LOG = logger<TaskService>()
        fun getInstance(project: Project): TaskService = FartProject.getInstance(project).context.tasks
    }
}
