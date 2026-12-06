package io.github.mlehmoine.wrangler.tasks

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import io.github.mlehmoine.wrangler.agents.AgentStatus
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.git.BranchTemplate
import io.github.mlehmoine.wrangler.git.GitCli
import io.github.mlehmoine.wrangler.git.WorktreeInfo
import io.github.mlehmoine.wrangler.git.WorktreeOps
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.repo.RepoLocator
import io.github.mlehmoine.wrangler.setup.WranglerConfig
import io.github.mlehmoine.wrangler.setup.ScriptCommand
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Immutable snapshot the UI observes (DESIGN §8: UI only observes). */
data class WranglerModel(
    val repoRoot: Path? = null,
    val tasks: List<TaskRecord> = emptyList(),
    val folders: List<FolderRecord> = emptyList(),
    val git: Map<String, TaskGitInfo> = emptyMap(),
    /** Worktrees of this repo not tracked by Wrangler (DESIGN §3.4); adoptable. */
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
 * checkout and its worktrees (see [RepoContext]). Persisted app-wide by [io.github.mlehmoine.wrangler.repo.WranglerRepos].
 */
class TaskService internal constructor(private val ctx: RepoContext) {
    private val state: WranglerState = ctx.state
    private val _model = MutableStateFlow(WranglerModel(repoRoot = ctx.mainRoot))
    val model: StateFlow<WranglerModel> = _model.asStateFlow()

    /** Lives as long as any window of the repository is open. */
    val scope: CoroutineScope get() = ctx.scope

    val ops = WorktreeOps(GitCli())

    init {
        // A setup that was running when the IDE quit or crashed never finished: say so, so it can be retried.
        synchronized(state) { state.tasks.filter { it.setup == SetupState.RUNNING }.forEach { it.setup = SetupState.FAILED } }
        publish()
    }

    // ---- Repository & config ------------------------------------------------------------

    /** The main checkout (shared by all worktrees), or null outside a git repository. */
    fun repoRoot(): Path? = ctx.mainRoot

    fun config(repo: Path): WranglerConfig = runCatching { WranglerConfig.load(repo) }.getOrElse {
        LOG.warn("Ignoring invalid ${WranglerConfig.FILE_NAME}: ${it.message}")
        WranglerConfig.EMPTY
    }

    /** This repository's preferences. Read-only: change them through this service, which holds the state lock. */
    fun settings(): WranglerState = state

    fun isScriptApproved(key: String): Boolean = synchronized(state) { key in state.approvedScripts }
    fun approveScript(key: String) = synchronized(state) { state.approvedScripts += key }
    fun rememberAgent(agentId: String) = synchronized(state) { state.lastAgentId = agentId }

    /** Later wins: built-in default → `.wrangler.json` → personal setting (DESIGN §3.3). */
    fun branchTemplate(config: WranglerConfig): String =
        state.branchTemplateOverride?.takeIf { it.isNotBlank() } ?: config.branchTemplate ?: BranchTemplate.DEFAULT

    suspend fun userName(repo: Path): String? = state.userTokenOverride?.takeIf { it.isNotBlank() } ?: ops.userName(repo)

    /** Personal override → `.wrangler.json` → the repository's default branch (main/master) → current branch. */
    suspend fun defaultBaseBranch(repo: Path, config: WranglerConfig): String =
        state.baseBranchOverride?.takeIf { it.isNotBlank() } ?: config.baseBranch
            ?: ops.defaultBranch(repo) ?: ops.currentBranch(repo) ?: "HEAD"

    fun setupCommand(config: WranglerConfig): ScriptCommand? = override(state.setupScriptOverride) ?: config.setup

    fun teardownCommand(config: WranglerConfig): ScriptCommand? = override(state.teardownScriptOverride) ?: config.teardown

    /** A personal script override is a command line (e.g. `npm run setup`), split like a shell would. */
    private fun override(line: String?): ScriptCommand? =
        line?.takeIf { it.isNotBlank() }?.let { com.intellij.util.execution.ParametersListUtil.parse(it) }?.takeIf { it.isNotEmpty() }?.let(::ScriptCommand)

    fun taskDir(taskId: String): Path = ctx.dataDir.resolve(taskId)

    // ---- Task lifecycle ------------------------------------------------------------------

    suspend fun createTask(req: CreateTaskRequest): TaskRecord {
        val repo = requireNotNull(repoRoot()) { WranglerBundle.message("taskService.notGitRepo") }
        val isMain = req.worktreePath == null
        if (isMain) check(_model.value.mainCheckoutHolder == null) { WranglerBundle.message("taskService.mainCheckoutBusy") }   // re-checked when added

        val existing = req.existingWorktree
        if (existing != null) {
            // Re-check: the worktree may have been removed or adopted since the dialog opened.
            val current = unmanagedWorktrees(repo).firstOrNull { normalize(it.path) == normalize(existing.path) }
                ?: throw IllegalStateException(WranglerBundle.message("taskService.notUnmanaged", existing.path))
            check(!current.prunable) { WranglerBundle.message("taskService.prunable", existing.path) }
        } else if (isMain) {
            if (req.createBranch) ops.switchToNewBranch(repo, req.branch)
        } else {
            ops.fetchBaseIfRemote(repo, req.baseBranch)
            if (!ops.hasCommits(repo))
                throw IllegalStateException(WranglerBundle.message("taskService.noCommits"))
            // "Use existing branch" for one that exists only on a remote: a local branch tracking it.
            val remote = if (req.createBranch || ops.hasLocalBranch(repo, req.branch)) null
                else ops.remoteBranches(repo).firstOrNull { it.substringAfter('/') == req.branch }
            val startPoint = remote ?: if (req.createBranch) req.baseBranch else req.branch
            if (!ops.resolvesToCommit(repo, startPoint))
                throw IllegalStateException(
                    if (req.createBranch) WranglerBundle.message("taskService.noBaseBranch", req.baseBranch)
                    else WranglerBundle.message("taskService.noBranch", req.branch)
                )
            Files.createDirectories(req.worktreePath.parent)
            if (remote != null) ops.addWorktree(repo, req.worktreePath, req.branch, remote, createBranch = true, track = true)
            else ops.addWorktree(repo, req.worktreePath, req.branch, req.baseBranch, req.createBranch)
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
            // Adopted worktrees never ran setup under Wrangler, so teardown won't run for them either (§3.7).
            setup = if (isMain) SetupState.SKIPPED else SetupState.NONE
        }
        mutate {
            if (isMain) check(state.tasks.none { it.mainCheckout && !it.archived }) { WranglerBundle.message("taskService.mainCheckoutBusy") }
            if (existing != null) check(!tracks(existing.path)) { WranglerBundle.message("taskService.alreadyTask", existing.path) }
            if (!isMain) task.taskNumber = nextTaskNumber()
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

    /** Marks setup as running unless it already is; false if it is (one setup per worktree at a time). */
    fun claimSetup(id: String): Boolean {
        var claimed = false
        mutate {
            // Not while the task is being removed: the script would run in a worktree being deleted.
            if (id in removing) return@mutate
            state.tasks.firstOrNull { it.id == id && it.setup != SetupState.RUNNING }?.let {
                it.setup = SetupState.RUNNING
                it.lastUpdated = System.currentTimeMillis()
                claimed = true
            }
        }
        return claimed
    }

    /** Ignored for a task that's gone (a late update after its removal). */
    fun setAgentStatus(taskId: String, status: AgentStatus) {
        _model.update { if (it.task(taskId) == null) it else it.copy(agents = it.agents + (taskId to status)) }
    }

    /** Opening/focusing a task's chat marks it read ("Done, unread" → "Idle"). */
    fun markRead(id: String) = updateTask(id, touch = false) { lastRead = System.currentTimeMillis() }

    fun rename(id: String, newName: String) = updateTask(id) { name = newName.trim() }

    /** Unarchiving a main-checkout task fails while another task holds the main checkout (DESIGN §3.8). */
    fun setArchived(id: String, archived: Boolean) = mutate {
        val task = state.tasks.firstOrNull { it.id == id } ?: return@mutate
        if (!archived && task.mainCheckout)
            check(state.tasks.none { it.id != id && it.mainCheckout && !it.archived }) { WranglerBundle.message("taskService.mainCheckoutBusyUnarchive") }
        task.archived = archived
        task.lastUpdated = System.currentTimeMillis()
    }

    fun forgetTask(id: String) {
        mutate { state.tasks.removeAll { it.id == id } }
        _model.update { it.copy(agents = it.agents - id) }
    }

    /** Tasks being removed: no agent starts or takes a prompt in them meanwhile ([beginRemoval] … [endRemoval]). */
    private val removing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** False when the task is already being removed. */
    fun beginRemoval(id: String): Boolean = synchronized(state) { removing.add(id) }

    /**
     * Read under the lock [claimSetup] holds: after [beginRemoval], either this sees setup running, or setup can't
     * start. The published model may lag behind by a moment.
     */
    fun isSetupRunning(id: String): Boolean = synchronized(state) { state.tasks.firstOrNull { it.id == id }?.setup == SetupState.RUNNING }
    fun endRemoval(id: String) { removing.remove(id) }
    fun isRemoving(id: String): Boolean = id in removing

    /** Adopts a worktree created outside Wrangler (DESIGN §3.4). Never moves it. */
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
        }
        mutate {
            check(!tracks(wt.path)) { WranglerBundle.message("taskService.alreadyTask", wt.path) }
            task.taskNumber = nextTaskNumber(); state.tasks += task
        }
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
    private val refreshLock = Mutex()

    /** Asks for a (debounced) git refresh; called on VCS events from any window of the repository. */
    fun requestRefresh() { refreshTicks.tryEmit(Unit) }

    /** Starts the debounced refresh loop and the slow poll, once per repository. */
    @OptIn(FlowPreview::class)
    fun startRefreshing() {
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch {
            refreshTicks.debounce(500.milliseconds).collect {
                // One failed refresh (a git oddity, out of file handles) mustn't stop the ones after it.
                try { refreshGit() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { LOG.warn("Git refresh failed", e) }
            }
        }
        scope.launch {
            while (true) {
                requestRefresh()
                delay(1.minutes)
            }
        }
    }

    /** One refresh at a time, so an older refresh can't publish over a newer one. */
    suspend fun refreshGit(): Unit = refreshLock.withLock {
        val repo = repoRoot() ?: return
        val worktrees = runCatching { ops.listWorktrees(repo) }.getOrElse {
            LOG.warn("git worktree list failed", it); return
        }
        val byPath = worktrees.associateBy { normalize(it.path) }
        val tasks = synchronized(state) { state.tasks.map { it.copy() } }
        val gitInfo = mutableMapOf<String, TaskGitInfo>()
        for (task in tasks.filter { !it.archived }) {
            val warnings = mutableListOf<String>()
            val wt = byPath[normalize(task.worktreePath)]
            val dirExists = Files.isDirectory(Path.of(task.worktreePath))
            if (!task.mainCheckout) {
                when {
                    !dirExists -> warnings += WranglerBundle.message("taskService.warning.dirMissing")
                    wt == null -> warnings += WranglerBundle.message("taskService.warning.notRegistered")
                }
                if (wt?.locked == true) warnings += wt.lockedReason?.let { WranglerBundle.message("taskService.warning.lockedReason", it) }
                    ?: WranglerBundle.message("taskService.warning.locked")
                if (wt?.prunable == true) warnings += WranglerBundle.message("taskService.warning.prunable")
                if (wt != null && wt.branch.orEmpty() != task.branch) {
                    warnings += if (wt.branch == null) WranglerBundle.message("taskService.warning.detached", task.branch)
                    else WranglerBundle.message("taskService.warning.branchChanged", task.branch, wt.branch.orEmpty())
                }
            } else {
                val current = ops.currentBranch(repo)
                if (current != task.branch) warnings += WranglerBundle.message("taskService.warning.branchChanged", task.branch,
                    current ?: WranglerBundle.message("taskService.warning.detachedBranch"))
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
        unmanaged(repo, ops.listWorktrees(repo), synchronized(state) { state.tasks.map { it.copy() } })

    private fun unmanaged(repo: Path, worktrees: List<WorktreeInfo>, tasks: List<TaskRecord>): List<WorktreeInfo> {
        val tracked = tasks.map { normalize(it.worktreePath) }.toSet()
        val repoNorm = normalize(repo.toString())
        return worktrees.filter { !it.bare && normalize(it.path) !in tracked && normalize(it.path) != repoNorm }
    }

    /** Merges [other]'s tasks into this repository's state (see [WranglerState.mergeFrom]). Returns true if any were added. */
    @org.jetbrains.annotations.TestOnly
    fun importTasks(other: WranglerState): Boolean {
        var added = 0
        mutate { added = state.mergeFrom(other) }
        return added > 0
    }

    // ---- Internals -----------------------------------------------------------------------

    /** Call with the state lock held. */
    private fun tracks(path: String) = state.tasks.any { normalize(it.worktreePath) == normalize(path) }

    /** Call with the state lock held. */
    private fun nextTaskNumber() = TaskNumbers.next(state.tasks.filter { !it.mainCheckout }.map { it.taskNumber })

    private fun mutate(block: () -> Unit) {
        synchronized(state) { block() }
        publish()
    }

    /** Under the lock, so an older snapshot can't be published over a newer one. */
    private fun publish() = synchronized(state) {
        val tasks = state.tasks.map { it.copy() }
        val folders = state.folders.map { it.copy() }
        _model.update { it.copy(tasks = tasks, folders = folders) }
    }

    private fun normalize(p: String): String = RepoLocator.norm(p)

    private fun newTaskId() = "t_" + UUID.randomUUID().toString().replace("-", "").take(6)

    companion object {
        private val LOG = logger<TaskService>()
        fun getInstance(project: Project): TaskService = WranglerProject.getInstance(project).context.tasks
    }
}
