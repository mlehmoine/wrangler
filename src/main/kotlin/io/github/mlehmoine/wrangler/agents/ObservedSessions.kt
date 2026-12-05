package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.diagnostic.logger
import io.github.mlehmoine.wrangler.git.GitCli
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import io.github.mlehmoine.wrangler.tasks.TaskRecord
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
 * Observed mode (DESIGN §4.2.2): for tasks you've chosen to watch, Claude Code started in the task's terminal reports
 * through hooks ([ClaudeHooks]) into an inbox file per task, and this turns that into the task's status. Events
 * written while the IDE was closed are read on the next start. A chat Wrangler runs for the task takes precedence.
 */
class ObservedSessions internal constructor(private val ctx: RepoContext) {
    private val tasks get() = ctx.tasks
    private val started = AtomicBoolean()
    private val watched = ConcurrentHashMap<String, Watch>()

    private class Watch(var offset: Long = 0, var state: ObservedState = ObservedState(), var lastReply: String? = null, var publishing: Boolean = false)

    fun inbox(taskId: String): Path = tasks.taskDir(taskId).resolve("hooks.jsonl")

    /** Only worktrees Wrangler manages: the main checkout's `.claude` settings are yours. */
    fun canWatch(task: TaskRecord) = !task.mainCheckout && !task.archived && Files.isDirectory(Path.of(task.worktreePath))

    /** Adds the hooks to the worktree and starts watching. Throws with a message for the user when it can't. */
    suspend fun enable(task: TaskRecord) = withContext(Dispatchers.IO) {
        require(canWatch(task)) { "Only tasks with their own worktree can be watched." }
        val worktree = Path.of(task.worktreePath)
        val inbox = inbox(task.id)
        Files.createDirectories(inbox.parent)
        if (!Files.exists(inbox)) Files.createFile(inbox)
        val settings = worktree.resolve(ClaudeHooks.SETTINGS)
        val text = if (Files.isRegularFile(settings)) Files.readString(settings) else null
        Files.createDirectories(settings.parent)
        Files.writeString(settings, ClaudeHooks.withHooks(text, ClaudeHooks.command(inbox)))
        keepOutOfGit(worktree)
        tasks.updateTask(task.id, touch = false) { observed = true }
    }

    /** Removes the hooks (leaving the rest of the settings file) and stops watching. */
    suspend fun disable(task: TaskRecord) = withContext(Dispatchers.IO) {
        val settings = Path.of(task.worktreePath).resolve(ClaudeHooks.SETTINGS)
        if (Files.isRegularFile(settings)) {
            val left = ClaudeHooks.withoutHooks(Files.readString(settings))
            if (left == null) Files.delete(settings) else Files.writeString(settings, left)
        }
        tasks.updateTask(task.id, touch = false) { observed = false }
        watched.remove(task.id)?.takeIf { it.publishing }?.let { handBack(task.id) }
    }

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
            while (true) {
                runCatching { poll(System.currentTimeMillis()) }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    LOG.warn("Reading observed-mode events failed", it)
                }
                delay(POLL_MS)
            }
        }
    }

    internal fun poll(now: Long) {
        val observed = tasks.model.value.tasks.filter { it.observed && !it.archived }
        watched.keys.retainAll(observed.map { it.id }.toSet())
        val stallMinutes = WranglerSettings.getInstance().state.stallMinutes
        for (task in observed) {
            val w = watched.getOrPut(task.id) { Watch() }
            val before = w.state
            read(task.id, w)
            if (w.state.lastTurnEndedAt != before.lastTurnEndedAt)
                w.lastReply = w.state.transcriptPath?.let { ObservedState.lastReply(Path.of(it)) } ?: w.lastReply
            val live = w.state.state.running
            if (live && !ctx.sessions.status(task.id).running) {
                val stalled = stallMinutes > 0 && w.state.state is SessionState.Working &&
                    now - (w.state.lastEventAt ?: now) >= stallMinutes * 60_000L
                val status = w.state.toStatus(w.lastReply, stalled)
                if (tasks.model.value.agents[task.id] != status) tasks.setAgentStatus(task.id, status)
                if (w.state.lastEventAt != before.lastEventAt) tasks.updateTask(task.id) {}
                w.publishing = true
            } else if (w.publishing) {
                w.publishing = false
                handBack(task.id)
            }
        }
    }

    /** The terminal session ended: show the task's own chat status again. */
    private fun handBack(taskId: String) = ctx.sessions.chat(taskId).publishStatus(null)

    /** New lines since [Watch.offset]. A large inbox is swapped for a fresh one once read (the state is folded already). */
    private fun read(taskId: String, w: Watch) {
        val file = inbox(taskId)
        val size = runCatching { Files.size(file) }.getOrNull() ?: return
        if (size < w.offset) w.offset = 0   // replaced
        if (size == w.offset) return
        val bytes = Files.newByteChannel(file).use { ch ->
            ch.position(w.offset)
            val buf = java.nio.ByteBuffer.allocate((size - w.offset).toInt())
            while (buf.hasRemaining() && ch.read(buf) > 0) {}
            buf.array().copyOf(buf.position())
        }
        // Only whole lines: a hook may be writing the rest right now.
        val end = bytes.lastIndexOf('\n'.code.toByte())
        if (end < 0) return
        w.state = ObservedState.of(String(bytes, 0, end + 1, Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }, w.state)
        w.offset += end + 1
        if (w.offset > MAX_INBOX) runCatching {
            val old = file.resolveSibling("hooks.old.jsonl")
            Files.move(file, old, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            // Lines a hook appended between the read and the move.
            val rest = Files.readAllBytes(old).drop(w.offset.toInt()).toByteArray()
            Files.write(file, rest, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            Files.deleteIfExists(old)
            w.offset = 0
        }
    }

    companion object {
        private val LOG = logger<ObservedSessions>()
        private const val POLL_MS = 1_000L
        private const val MAX_INBOX = 1L shl 20
    }
}
