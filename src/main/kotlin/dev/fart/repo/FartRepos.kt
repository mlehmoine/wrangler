package dev.fart.repo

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
import dev.fart.agents.SessionManager
import dev.fart.git.WorktreePaths
import dev.fart.setup.SetupService
import dev.fart.tasks.FartState
import dev.fart.tasks.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** App-level storage (`fart.xml` in the IDE config): one entry per repository, keyed by its main checkout. */
class FartReposState {
    @XCollection(style = XCollection.Style.v2)
    var repos: MutableList<RepoEntry> = mutableListOf()
}

@Tag("repo")
class RepoEntry {
    @Attribute var key: String = ""
    @Property(surroundWithTag = false)
    var state: FartState = FartState()
}

/**
 * Everything Fart keeps for one repository, shared by every IDE window opened on it — the main checkout
 * and any of its worktrees. Tasks, agent sessions and setup live here, not in a project, so a worktree
 * window can show and continue its task's chat, and agents keep running when the primary window closes.
 * The context closes (stopping its agents) when the last window of the repository closes.
 */
class RepoContext internal constructor(
    val key: String,
    /** The main checkout, or null when the project isn't in a git repository. */
    val mainRoot: Path?,
    internal val state: FartState,
    parentScope: CoroutineScope,
) {
    val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    /** Logs and per-task files: `<system>/fart/repo-<hash>/`. */
    val dataDir: Path = Path.of(PathManager.getSystemPath(), "fart", "repo-" + WorktreePaths.shortHash(key))

    val tasks: TaskService = TaskService(this)
    val sessions: SessionManager = SessionManager(this)
    val setup: SetupService = SetupService(this)

    /** Open windows on this repository. */
    fun projects(): List<Project> = ProjectManager.getInstance().openProjects
        .filter { !it.isDisposed && FartRepos.getInstance().contextKey(it) == key }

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
@State(name = "FartRepos", storages = [Storage("fart.xml")])
class FartRepos(private val scope: CoroutineScope) : PersistentStateComponent<FartReposState> {
    private var state = FartReposState()
    private val contexts = ConcurrentHashMap<String, RepoContext>()

    override fun getState(): FartReposState = state
    override fun loadState(loaded: FartReposState) { state = loaded }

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
            contexts.getOrPut(key) { RepoContext(key, location(project)?.mainRoot, entry(key).state, scope) }
        }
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
        private val LOCATION = Key.create<Optional<RepoLocation>>("Fart.RepoLocation")
        fun getInstance(): FartRepos = service()
    }
}

/** Per-window Fart state: the window's coroutine scope and which worktree, if any, it is scoped to. */
@Service(Service.Level.PROJECT)
class FartProject(private val project: Project, val scope: CoroutineScope) : Disposable {
    val context: RepoContext get() = FartRepos.getInstance().forProject(project)

    /**
     * Non-null in a window opened on a linked worktree: the tool window then shows only that worktree's
     * task (or the worktree itself, if no task tracks it yet).
     */
    val scopedWorktree: String?
        get() = FartRepos.getInstance().location(project)?.takeIf { it.isLinkedWorktree }?.worktreeRoot?.toString()

    override fun dispose() = FartRepos.getInstance().projectClosed(project)

    companion object {
        fun getInstance(project: Project): FartProject = project.getService(FartProject::class.java)
    }
}

/**
 * Tasks used to be stored per project in `.idea/fart.xml`. Read once, merged into the repository's
 * shared state on project open, then cleared so the old entry disappears from the file.
 */
@Service(Service.Level.PROJECT)
@State(name = "Fart", storages = [Storage("fart.xml")])
class LegacyFartState : PersistentStateComponent<FartState> {
    var legacy: FartState = FartState()
    override fun getState(): FartState = legacy
    override fun loadState(loaded: FartState) { legacy = loaded }

    companion object {
        fun getInstance(project: Project): LegacyFartState = project.getService(LegacyFartState::class.java)
    }
}
