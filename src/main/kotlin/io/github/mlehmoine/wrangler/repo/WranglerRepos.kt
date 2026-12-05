package io.github.mlehmoine.wrangler.repo

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Key
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Property
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.git.WorktreePaths
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.tasks.WranglerState
import io.github.mlehmoine.wrangler.tasks.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** App-level storage (`wrangler.xml` in the IDE config): one entry per repository, keyed by its main checkout. */
class WranglerReposState {
    @XCollection(style = XCollection.Style.v2)
    var repos: MutableList<RepoEntry> = mutableListOf()

    /** Set once Fart's state has been looked for, found or not (see [FartImport]). */
    var fartImportDone: Boolean = false
}

@Tag("repo")
class RepoEntry {
    @Attribute var key: String = ""
    @Property(surroundWithTag = false)
    var state: WranglerState = WranglerState()
}

/**
 * Everything Wrangler keeps for one repository, shared by every IDE window opened on it — the main checkout
 * and any of its worktrees. Tasks, agent sessions and setup live here, not in a project, so a worktree
 * window can show and continue its task's chat, and agents keep running when the primary window closes.
 * The context closes (stopping its agents) when the last window of the repository closes.
 */
class RepoContext internal constructor(
    val key: String,
    /** The main checkout, or null when the project isn't in a git repository. */
    val mainRoot: Path?,
    internal val state: WranglerState,
    parentScope: CoroutineScope,
) {
    val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    /** Logs and per-task files: `<system>/wrangler/repo-<hash>/`. */
    val dataDir: Path = Path.of(PathManager.getSystemPath(), "wrangler", "repo-" + WorktreePaths.shortHash(key))

    val tasks: TaskService = TaskService(this)
    val sessions: SessionManager = SessionManager(this)
    val setup: SetupService = SetupService(this)
    val attention = io.github.mlehmoine.wrangler.ui.AttentionNotifier(this)
    val observed = io.github.mlehmoine.wrangler.agents.ObservedSessions(this)

    /** Open windows on this repository. */
    fun projects(): List<Project> = ProjectManager.getInstance().openProjects
        .filter { !it.isDisposed && WranglerRepos.getInstance().contextKey(it) == key }

    /**
     * The window to use for dialogs, notifications and Local History about a task: the window showing
     * [worktreePath] if open, else the main checkout's, else any window of the repository.
     */
    fun projectFor(worktreePath: String? = null): Project? {
        val open = projects()
        fun at(path: String) = open.firstOrNull { p -> p.basePath?.let { RepoLocator.samePath(it, path) } == true }
        return worktreePath?.let(::at) ?: mainRoot?.let { at(it.toString()) } ?: open.firstOrNull()
    }

    internal fun close() = scope.cancel()
}

@Service(Service.Level.APP)
// Machine-specific (absolute paths, script approvals): never synced. Shares the file with WranglerSettings.
@State(name = "WranglerRepos", storages = [Storage("wrangler.xml", roamingType = com.intellij.openapi.components.RoamingType.DISABLED)])
class WranglerRepos(private val scope: CoroutineScope) : PersistentStateComponent<WranglerReposState> {
    private var state = WranglerReposState()
    private val contexts = ConcurrentHashMap<String, RepoContext>()

    /**
     * A copy for the IDE to save on its own thread: each repository's state is copied under the lock its
     * [TaskService] changes it with, so a save never sees a half-made change.
     */
    override fun getState(): WranglerReposState = synchronized(this) {
        WranglerReposState().also { copy ->
            copy.fartImportDone = state.fartImportDone
            copy.repos = state.repos.mapTo(mutableListOf()) { e ->
                RepoEntry().also { it.key = e.key; it.state = synchronized(e.state) { e.state.copy() } }
            }
        }
    }

    /**
     * Only before any repository is open. Later (e.g. Settings Sync reloading `wrangler.xml`), open repositories
     * keep their live state, which would otherwise be detached from what is saved.
     */
    override fun loadState(loaded: WranglerReposState) = synchronized(this) {
        if (contexts.isEmpty()) state = loaded
        else LOG.info("Ignoring a reload of wrangler.xml while repositories are open")
    }

    /** Where [project] sits in git terms; cached for the project's lifetime. */
    fun location(project: Project): RepoLocation? {
        project.getUserData(LOCATION)?.let { return it.orElse(null) }
        val loc = project.basePath?.let { RepoLocator.locate(Path.of(it)) }
        project.putUserData(LOCATION, Optional.ofNullable(loc))
        return loc
    }

    fun contextKey(project: Project): String =
        location(project)?.mainRoot?.toString() ?: ("project:" + (project.basePath ?: project.locationHash))

    fun forProject(project: Project): RepoContext {
        val key = contextKey(project)
        contexts[key]?.let { return it }
        return synchronized(this) {
            importFromFartOnce()
            contexts.getOrPut(key) { RepoContext(key, location(project)?.mainRoot, entry(key).state, scope) }
        }
    }

    /** What the import from Fart brought in, until the first window has said so. */
    @Volatile var fartImport: FartImport.Result? = null

    /** Before any repository is loaded, so the import can't race a live context's state. */
    private fun importFromFartOnce() {
        if (state.fartImportDone) return
        state.fartImportDone = true
        fartImport = FartImport.run(state)?.takeIf { it.tasks > 0 }
    }

    private fun entry(key: String): RepoEntry =
        state.repos.firstOrNull { it.key == key } ?: RepoEntry().also { it.key = key; state.repos += it }

    /** Called as each window closes: the last window of a repository stops its agents. */
    internal fun projectClosed(project: Project) {
        val key = contextKey(project)
        val others = ProjectManager.getInstance().openProjects.any { it !== project && !it.isDisposed && contextKey(it) == key }
        if (!others) synchronized(this) { contexts.remove(key) }?.close()
    }

    companion object {
        private val LOG = com.intellij.openapi.diagnostic.logger<WranglerRepos>()
        private val LOCATION = Key.create<Optional<RepoLocation>>("Wrangler.RepoLocation")
        fun getInstance(): WranglerRepos = service()
    }
}

/** Per-window Wrangler state: the window's coroutine scope and which worktree, if any, it is scoped to. */
@Service(Service.Level.PROJECT)
class WranglerProject(private val project: Project, val scope: CoroutineScope) : Disposable {
    val context: RepoContext get() = WranglerRepos.getInstance().forProject(project)

    /**
     * Non-null in a window opened on a linked worktree: the tool window then shows only that worktree's
     * task (or the worktree itself, if no task tracks it yet).
     */
    val scopedWorktree: String?
        get() = WranglerRepos.getInstance().location(project)?.takeIf { it.isLinkedWorktree }?.worktreeRoot?.toString()

    override fun dispose() = WranglerRepos.getInstance().projectClosed(project)

    companion object {
        fun getInstance(project: Project): WranglerProject = project.getService(WranglerProject::class.java)
    }
}
