package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.git.GitCli
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.util.TextFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Observed mode (DESIGN §4.2.2), for tasks you've chosen to watch:
 * - Claude Code started in the task's worktree reports through hooks ([ClaudeHooks]) into an inbox directory per
 *   task, which becomes the task's status; its transcript is shown read-only in the task's chat ([ClaudeTranscript]).
 * - Other agents ([TerminalAgents]) are found by their process: running, or not. So is Claude Code, to notice a session
 *   that ended without saying so (its terminal closed, or killed).
 * Events written while the IDE was closed are read on the next start. A chat Wrangler runs for the task takes precedence.
 */
class ObservedSessions internal constructor(private val ctx: RepoContext) {
    private val tasks get() = ctx.tasks
    private val started = AtomicBoolean()
    /** Held by [poll] and while [disable] stops watching, so a poll can't bring back what disable just cleared. */
    private val lock = Any()
    private val watched = ConcurrentHashMap<String, Watch>()

    /** Written by [poll] under [lock]; [state] and [process] are also read from other threads, without it. */
    private class Watch(
        @Volatile var state: ObservedState = ObservedState(),
        var lastReply: String? = null,
        var publishing: Boolean = false,
        /** Another agent found running in the worktree, by name. */
        @Volatile var process: String? = null,
        var transcriptPath: String? = null,
        var transcriptOffset: Long = 0,
        var terminalShown: Boolean? = null,
        /** Process checks in a row that found no Claude Code while the hooks say a session is open. */
        var claudeMissing: Int = 0,
    )
    private var polls = 0

    fun inbox(taskId: String): Path = tasks.taskDir(taskId).resolve("hooks")

    /** Only worktrees Wrangler manages: the main checkout's `.claude` settings are yours. */
    fun canWatch(task: TaskRecord) = !task.mainCheckout && !task.archived && Files.isDirectory(Path.of(task.worktreePath))

    /** Adds the hooks to the worktree and starts watching. Throws with a message for the user when it can't. */
    suspend fun enable(task: TaskRecord) = withContext(Dispatchers.IO) {
        require(canWatch(task)) { WranglerBundle.message("observedSessions.error.noWorktree") }
        val worktree = Path.of(task.worktreePath)
        val inbox = inbox(task.id)
        Files.createDirectories(inbox)
        // From before events had a file each.
        Files.deleteIfExists(inbox.resolveSibling("hooks.jsonl"))
        val settings = settingsFile(worktree)
        val text = if (Files.isRegularFile(settings)) Files.readString(settings) else null
        val command = ClaudeHooks.command(inbox)
        // Rewritten only when the hooks aren't current: rewriting drops the file's own formatting.
        if (text == null || !ClaudeHooks.hasHooks(text, command)) writeAtomically(settings, ClaudeHooks.withHooks(text, command))
        keepOutOfGit(worktree)
        tasks.updateTask(task.id, touch = false) { observed = true }
    }

    /** Removes the hooks (leaving the rest of the settings file) and stops watching. */
    suspend fun disable(task: TaskRecord) = withContext(Dispatchers.IO) {
        val worktree = Path.of(task.worktreePath)
        val settings = runCatching { settingsFile(worktree) }.getOrNull()
        if (settings != null && Files.isRegularFile(settings)) {
            val left = ClaudeHooks.withoutHooks(Files.readString(settings))
            if (left == null) Files.delete(settings) else writeAtomically(settings, left)
        }
        synchronized(lock) {
            tasks.updateTask(task.id, touch = false) { observed = false }
            watched.remove(task.id)?.let { stopShowing(task.id, it) }
        }
        // Events nobody will read: a later Watch starts from what happens then.
        ClaudeHooks.drain(inbox(task.id))
    }

    /**
     * The worktree's Claude settings file, refusing one that leads outside the worktree: a repository can commit
     * `.claude` as a link (to your `~/.claude`, say), and Wrangler must not write hooks there.
     */
    private fun settingsFile(worktree: Path): Path {
        val settings = worktree.resolve(ClaudeHooks.SETTINGS)
        val real = worktree.toRealPath()
        var existing: Path? = settings
        while (existing != null && !Files.exists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        require(existing != null && existing.toRealPath().startsWith(real)) { WranglerBundle.message("observedSessions.error.settingsOutside", ClaudeHooks.SETTINGS) }
        return settings
    }

    /** Claude Code in the terminal may read the file at any moment: never let it see half of it. */
    private fun writeAtomically(file: Path, text: String) = io.github.mlehmoine.wrangler.util.TextFiles.writeAtomically(file, text)

    /** An agent is running in the task's terminal: Claude Code by its hooks, another by its process. */
    fun isLive(taskId: String): Boolean = watched[taskId]?.let { it.state.state.running || it.process != null } == true

    /** Which agent, for messages: "Claude Code", "Gemini CLI"… */
    fun liveAgent(taskId: String): String? = watched[taskId]?.let { w ->
        if (w.state.state.running) TerminalAgents.CLAUDE else w.process
    }

    /** The Claude Code session last seen in the task's terminal, once it has ended: what Take Over in Chat resumes. */
    fun endedSessionId(taskId: String): String? = watched[taskId]?.state?.takeIf { !it.state.running }?.sessionId

    /**
     * `.claude/settings.local.json` must not show up as uncommitted work (that would block Remove). Claude Code ignores
     * it when it creates the file itself; when Wrangler does, it adds it to the repository's `info/exclude`, which
     * every worktree shares and nobody commits.
     */
    private suspend fun keepOutOfGit(worktree: Path) {
        val git = GitCli()
        if (git.run(worktree, "check-ignore", "-q", ClaudeHooks.SETTINGS).ok) return
        val common = git.run(worktree, "rev-parse", "--git-common-dir").takeIf { it.ok }?.stdout?.trim() ?: return
        val exclude = worktree.resolve(common).normalize().resolve("info").resolve("exclude")
        Files.createDirectories(exclude.parent)
        val existing = if (Files.exists(exclude)) Files.readString(exclude) else ""
        val line = "/" + ClaudeHooks.SETTINGS
        if (existing.lines().any { it.trim() == line }) return
        Files.writeString(exclude, (if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n") + "# Wrangler (observed mode)\n$line\n",
            StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        ctx.scope.launch(Dispatchers.IO) {
            // Hooks installed by an older Wrangler write somewhere else: put in the current ones.
            for (task in tasks.model.value.tasks.filter { it.observed && canWatch(it) })
                runCatching { enable(task) }.onFailure { LOG.info("Could not update the hooks of ${task.name}", it) }
            while (true) {
                runCatching { poll(System.currentTimeMillis()) }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    LOG.warn("Reading observed-mode events failed", it)
                }
                delay(POLL_MS)
            }
        }
    }

    internal fun poll(now: Long) = synchronized(lock) {
        val all = tasks.model.value.tasks.filter { it.observed }
        // Archived: nobody looks, so only keep the inbox from growing.
        all.filter { it.archived }.forEach { ClaudeHooks.drain(inbox(it.id)) }
        val observed = all.filter { !it.archived }
        val ids = observed.map { it.id }.toSet()
        for (id in watched.keys.filter { it !in ids }) watched.remove(id)?.let { stopShowing(id, it) }
        val stallMinutes = WranglerSettings.getInstance().state.stallMinutes
        val processes = if (polls++ % PROCESS_EVERY == 0) runCatching {
            TerminalAgents.detect(observed.associate { it.id to Path.of(it.worktreePath) }, ctx.sessions.agentPids())
        }.getOrNull() else null
        for (task in observed) {
            val w = watched.getOrPut(task.id) { Watch() }
            val before = w.state
            w.state = ObservedState.of(ClaudeHooks.drain(inbox(task.id), now), w.state)
            if (processes != null) {
                val found = processes[task.id].orEmpty()
                w.process = found.firstOrNull { it != TerminalAgents.CLAUDE }
                // The hooks say a session is open, but twice running no Claude Code was there: it ended without a
                // SessionEnd (its terminal closed, or it was killed).
                w.claudeMissing = if (w.state.state.running && TerminalAgents.CLAUDE !in found) w.claudeMissing + 1 else 0
                if (w.claudeMissing >= 2) {
                    w.state = w.state.copy(state = SessionState.Ended(EndReason.EXITED, null), activity = null, turnStartedAt = null)
                    w.claudeMissing = 0
                }
            }
            if (w.state.lastTurnEndedAt != before.lastTurnEndedAt)
                w.lastReply = w.state.transcriptPath?.let { ObservedState.lastReply(Path.of(it)) } ?: w.lastReply
            val chatRunning = ctx.sessions.status(task.id).running
            // Wrangler's own chat shows its own conversation.
            // Not while it's removed: that would make its chat again, after the removal dropped it.
            if (!chatRunning && !tasks.isRemoving(task.id)) followTranscript(task.id, w)
            val hooks = w.state.state.running
            val live = hooks || w.process != null
            if (live && !chatRunning) {
                val stalled = stallMinutes > 0 && w.state.state is SessionState.Working &&
                    now - (w.state.lastEventAt ?: now) >= stallMinutes * 60_000L
                val status = if (hooks) w.state.toStatus(w.lastReply, stalled)
                    else AgentStatus(SessionState.Idle, activity = WranglerBundle.message("observedSessions.status.processRunning", w.process.orEmpty()), observed = true, terminalAgent = w.process, processOnly = true)
                if (tasks.model.value.agents[task.id] != status) tasks.setAgentStatus(task.id, status)
                if (w.state.lastEventAt != before.lastEventAt) tasks.updateTask(task.id) {}
                w.publishing = true
            } else if (w.publishing) {
                w.publishing = false
                handBack(task.id)
            }
        }
    }

    /** The task is no longer watched: its chat shows its own status, and no terminal view. */
    private fun stopShowing(taskId: String, w: Watch) {
        if (w.publishing) handBack(taskId)
        if (w.terminalShown != null) ctx.sessions.existingChat(taskId)?.hideTerminal()
    }

    /**
     * Shows the Claude Code session's transcript, read-only, in the task's chat: from where it was left, or the last
     * [TRANSCRIPT_TAIL] bytes the first time. Only whole lines; the rest is read next time.
     */
    private fun followTranscript(taskId: String, w: Watch) {
        val path = w.state.transcriptPath ?: return
        val file = runCatching { Path.of(path) }.getOrNull() ?: return
        val size = runCatching { Files.size(file) }.getOrNull() ?: return
        var skipPartial = false
        if (path != w.transcriptPath) {
            w.transcriptPath = path
            w.transcriptOffset = (size - TRANSCRIPT_TAIL).coerceAtLeast(0)
            skipPartial = w.transcriptOffset > 0
        }
        val (lines, offset) = runCatching { TextFiles.newLines(file, w.transcriptOffset, skipPartial) }.getOrNull() ?: return
        w.transcriptOffset = offset
        val events = lines.flatMap { ClaudeTranscript.events(it) }
        val live = w.state.state.running
        if (events.isNotEmpty() || w.terminalShown != live) {
            ctx.sessions.chat(taskId).showTerminal(w.state.sessionId ?: path, events, live)
            w.terminalShown = live
        }
    }

    /** The terminal session ended: show the task's own chat status again. A removed task has none: none is made for it. */
    private fun handBack(taskId: String) {
        if (tasks.model.value.task(taskId) != null) ctx.sessions.chat(taskId).publishStatus(null)
    }

    companion object {
        private val LOG = logger<ObservedSessions>()
        private const val POLL_MS = 1_000L
        private const val TRANSCRIPT_TAIL = 1L shl 20
        /** Looking for agents' processes is slower: every few polls. */
        private const val PROCESS_EVERY = 5
    }
}
