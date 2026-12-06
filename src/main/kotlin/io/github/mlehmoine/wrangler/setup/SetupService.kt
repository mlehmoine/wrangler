package io.github.mlehmoine.wrangler.setup

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Runs project setup/teardown scripts for tasks (DESIGN §3.7): only in trusted projects, only after
 * the user approved this exact command, with output saved to the task's log.
 *
 * Setup's output also streams into a card at the top of the task's chat (DESIGN §3.1), rebuilt from the log after a
 * restart. Teardown has no card: it runs as the task, and its chat, go away.
 */
class SetupService internal constructor(private val ctx: RepoContext) {
    private val tasks get() = ctx.tasks

    fun logFile(task: TaskRecord, event: ScriptContext.Event): Path = tasks.taskDir(task.id).resolve("${event.value}.log")

    /**
     * Runs setup if configured. Returns true when the agent may start (no script, or it succeeded).
     *
     * @param explicit the user asked for setup (Retry Setup, or adopting with "run setup"): then every outcome is
     *   reported, including why it didn't run. Otherwise only failures are.
     */
    suspend fun runSetup(task: TaskRecord, explicit: Boolean = false): Boolean {
        if (tasks.isRemoving(task.id)) {
            if (explicit) notify(task, WranglerBundle.message("setupService.notify.removing", task.name), NotificationType.INFORMATION)
            return false
        }
        if (task.mainCheckout) {
            if (explicit) notify(task, WranglerBundle.message("setupService.notify.mainCheckout", task.name), NotificationType.INFORMATION)
            return true
        }
        val repo = tasks.repoRoot() ?: run {
            if (explicit) notify(task, WranglerBundle.message("setupService.notify.noRepo", task.name))
            return false
        }
        val config = tasks.config(repo)
        val command = tasks.setupCommand(config) ?: run {
            tasks.updateTask(task.id, touch = false) { if (setup != SetupState.RUNNING) setup = SetupState.SKIPPED }
            // An invalid .wrangler.json is always reported: otherwise the agent starts in a worktree that was never set up.
            val invalid = configError(repo)
            if (explicit || invalid != null) notify(task, WranglerBundle.message("setupService.notify.didNotRun", task.name, invalid ?: whyNoScript(repo)), actions = arrayOf(retryAction(task)))
            return true
        }
        when (val permission = permission(command, task, repo, config)) {
            Permission.ALLOWED -> {}
            else -> {
                tasks.updateTask(task.id, touch = false) { if (setup != SetupState.RUNNING) setup = SetupState.SKIPPED }
                if (explicit) notify(task, WranglerBundle.message("setupService.notify.didNotRun", task.name, when (permission) {
                    Permission.UNTRUSTED -> WranglerBundle.message("setupService.reason.untrusted")
                    else -> WranglerBundle.message("setupService.reason.declined", command.argv.joinToString(" "))
                }), actions = arrayOf(retryAction(task)))
                return true
            }
        }
        if (!tasks.claimSetup(task.id)) {
            if (explicit && tasks.model.value.task(task.id) != null && !tasks.isRemoving(task.id)) notify(task, WranglerBundle.message("setupService.notify.alreadyRunning", task.name), NotificationType.INFORMATION)
            return false
        }
        val result = try {
            run(task, command, ScriptContext.Event.SETUP, repo)
        } catch (e: Throwable) {
            // Cancelled (the last window closed) or broken: never left "running".
            tasks.updateTask(task.id) { setup = SetupState.FAILED }
            throw e
        }
        tasks.updateTask(task.id) {
            setup = if (result.success) SetupState.OK else SetupState.FAILED
            if (result.success) info = result.info.toMutableMap()
        }
        if (!result.success) notify(task, WranglerBundle.message("setupService.notify.failed", task.name, describe(result)) +
            (missingScript(command, repo)?.let { " " + WranglerBundle.message("setupService.notify.missingScript", it.toString()) } ?: "") +
            " " + WranglerBundle.message("setupService.notify.log", logFile(task, ScriptContext.Event.SETUP).toString()),
            actions = arrayOf(logAction(task), retryAction(task)))
        else if (explicit) notify(task, WranglerBundle.message("setupService.notify.finished", task.name) +
            (result.info.takeIf { it.isNotEmpty() }?.let { " " + WranglerBundle.message("setupService.notify.reported", it.entries.joinToString(", ") { (k, v) -> "$k=$v" }) } ?: ""),
            NotificationType.INFORMATION)
        return result.success
    }

    /** Why `.wrangler.json` in the main checkout can't be read; null when it's fine or there's none. */
    private fun configError(repo: Path): String? {
        val file = WranglerConfig.file(repo) ?: return null
        val error = runCatching { WranglerConfig.load(repo) }.exceptionOrNull() ?: return null
        return WranglerBundle.message("setupService.configInvalid", file.fileName.toString(), error.message.toString())
    }

    /**
     * Why no setup script is configured. `.wrangler.json` is read from the main checkout, so it disappears when the main
     * checkout switches to a branch that doesn't have it, which is easy to miss.
     */
    private suspend fun whyNoScript(repo: Path): String {
        val file = WranglerConfig.file(repo)
        if (file == null) {
            val branch = runCatching { tasks.ops.currentBranch(repo) }.getOrNull()
            return if (branch == null) WranglerBundle.message("setupService.noConfig", WranglerConfig.FILE_NAME, repo.toString())
                else WranglerBundle.message("setupService.noConfigOnBranch", WranglerConfig.FILE_NAME, repo.toString(), branch)
        }
        return configError(repo) ?: WranglerBundle.message("setupService.noSetupEntry", file.fileName.toString())
    }

    /**
     * Runs teardown if configured and if setup ever ran under Wrangler (DESIGN §3.7, adopted worktrees).
     * Returns null on success / nothing to do, else why it didn't succeed (see [io.github.mlehmoine.wrangler.tasks.TaskRemover.Result.TeardownFailed]).
     */
    suspend fun runTeardown(task: TaskRecord): String? {
        if (task.mainCheckout || task.setup !in setOf(SetupState.OK, SetupState.FAILED)) return null
        val repo = tasks.repoRoot() ?: return WranglerBundle.message("setupService.teardown.noRepo")
        val config = tasks.config(repo)
        val command = tasks.teardownCommand(config) ?: return configError(repo)?.let { WranglerBundle.message("setupService.teardown.didNotRun", it) }
        when (permission(command, task, repo, config)) {
            Permission.ALLOWED -> {}
            Permission.UNTRUSTED -> return WranglerBundle.message("setupService.teardown.untrusted")
            Permission.DECLINED -> return WranglerBundle.message("setupService.teardown.declined")
        }
        val result = run(task, command, ScriptContext.Event.TEARDOWN, repo)
        return if (result.success) null else describe(result)
    }

    /** The setup card for [task]'s chat, from its last setup's log; null when setup never ran. */
    fun setupCard(task: TaskRecord): ChatItem.ToolCard? {
        val status = when (task.setup) {
            SetupState.OK -> ToolStatus.COMPLETED
            SetupState.FAILED -> ToolStatus.FAILED
            SetupState.RUNNING -> ToolStatus.IN_PROGRESS
            else -> return null
        }
        val log = logFile(task, ScriptContext.Event.SETUP)
        val times = runCatching { Files.readAttributes(log, java.nio.file.attribute.BasicFileAttributes::class.java) }.getOrNull() ?: return null
        return setupCardOf(readTail(log), status, times.creationTime().toMillis(), times.lastModifiedTime().toMillis().takeIf { status.finished })
    }

    private suspend fun run(task: TaskRecord, command: ScriptCommand, event: ScriptContext.Event, repo: Path): ScriptResult {
        val dir = tasks.taskDir(task.id)
        Files.createDirectories(dir)
        val log = logFile(task, event)
        val script = ScriptContext(
            event = event,
            taskId = task.id, taskName = task.name, taskSlug = task.slug,
            taskNumber = task.taskNumber.takeIf { it > 0 },
            branch = task.branch, baseBranch = task.baseBranch,
            worktree = task.worktreePath, mainCheckout = repo.toString(),
            ticketId = task.ticketId, ticketUrl = task.ticketUrl,
            outputFile = dir.resolve("${event.value}.out").toString(),
            info = task.info,
            legacyNames = tasks.config(repo).legacy,
        )
        // A new file, so its creation time is this run's start (the card's duration).
        Files.deleteIfExists(log)
        Files.writeString(log, "$ ${command.argv.joinToString(" ")}\n")
        val started = System.currentTimeMillis()
        val chat = if (event == ScriptContext.Event.SETUP) ctx.sessions.chat(task.id) else null
        fun show(status: ToolStatus) =
            chat?.showSetup(setupCardOf(readTail(log), status, started, System.currentTimeMillis().takeIf { status.finished }))
        val result = try {
            coroutineScope {
                val follow = chat?.let { launch(Dispatchers.IO) { while (true) { show(ToolStatus.IN_PROGRESS); delay(FOLLOW_MS) } } }
                try {
                    runCancellable(task, event) { ScriptRunner(repo).run(command, script, log) }
                        .also { appendLog(log, if (it.cancelled) "\n[cancelled]\n" else "\n[exit ${it.exitCode}]\n") }
                } catch (e: java.io.IOException) {
                    appendLog(log, "\nFailed to start: ${e.message}\n")
                    ScriptResult(null, emptyMap())
                } finally {
                    follow?.cancel()
                }
            }
        } catch (e: Throwable) {
            show(ToolStatus.FAILED)
            throw e
        }
        show(if (result.success) ToolStatus.COMPLETED else ToolStatus.FAILED)
        return result
    }

    /**
     * Setup runs under a background progress the user can cancel: a script that never ends (one that starts a server
     * in the foreground) would otherwise hold the task in "Setting up" until the IDE restarts. Cancelling kills the
     * script's processes ([ScriptRunner]). Teardown already runs under the removal's progress.
     */
    private suspend fun runCancellable(task: TaskRecord, event: ScriptContext.Event, block: suspend () -> ScriptResult): ScriptResult {
        val project = ctx.projectFor(task.worktreePath)
        if (event != ScriptContext.Event.SETUP || project == null) return block()
        return try {
            com.intellij.platform.ide.progress.withBackgroundProgress(project, WranglerBundle.message("setupService.progress", task.name), cancellable = true) { block() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Still active: only the progress was cancelled, by the user. Otherwise this coroutine itself is.
            if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == false) throw e
            ScriptResult(null, emptyMap(), cancelled = true)
        }
    }

    private fun appendLog(log: Path, text: String) =
        Files.writeString(log, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)

    private enum class Permission { ALLOWED, UNTRUSTED, DECLINED }

    /**
     * Trusted project + explicit approval of this exact command and, when it names a script file, of that file's
     * current content: a `git pull` or a branch switch in the main checkout that changes the script asks again.
     */
    private suspend fun permission(command: ScriptCommand, task: TaskRecord, repo: Path, config: WranglerConfig): Permission {
        val project = ctx.projectFor(task.worktreePath) ?: return Permission.UNTRUSTED
        if (!TrustedProjects.isProjectTrusted(project)) return Permission.UNTRUSTED
        val key = approvalKey(command, repo, Path.of(task.worktreePath))
        if (tasks.isScriptApproved(key)) return Permission.ALLOWED
        val source = if (command == config.setup || command == config.teardown) WranglerBundle.message("setupService.source.repository", config.fileName)
            else WranglerBundle.message("setupService.source.settings")
        val ok = withContext(Dispatchers.EDT) {
            Messages.showYesNoDialog(
                project,
                WranglerBundle.message("setupService.approve.message", command.argv.joinToString(" "), source),
                WranglerBundle.message("setupService.approve.title"),
                WranglerBundle.message("setupService.approve.allow"), WranglerBundle.message("setupService.approve.decline"), Messages.getWarningIcon(),
            ) == Messages.YES
        }
        if (ok) tasks.approveScript(key)
        return if (ok) Permission.ALLOWED else Permission.DECLINED
    }

    /** The script's path when it names a file (not a bare command on PATH) that isn't there. */
    private fun missingScript(command: ScriptCommand, repo: Path): Path? {
        val exe = command.argv.first()
        if (!ScriptRunner.isPath(exe)) return null
        return Path.of(ScriptRunner.resolveExecutable(repo, exe)).takeIf { !Files.exists(it) }
    }

    private fun describe(r: ScriptResult) = when {
        r.cancelled -> WranglerBundle.message("setupService.result.cancelled")
        r.exitCode == null -> WranglerBundle.message("setupService.result.couldNotStart")
        else -> WranglerBundle.message("setupService.result.failed", r.exitCode.toString())
    }

    private fun notify(task: TaskRecord, text: String, type: NotificationType = NotificationType.WARNING, vararg actions: AnAction) {
        NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            // Notifications are HTML; task names can come from ticket titles.
            .createNotification(com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text), type)
            .also { n -> actions.forEach(n::addAction) }
            .notify(ctx.projectFor(task.worktreePath))
    }

    /** UI guidelines: a warning offers the action that fixes it. */
    private fun retryAction(task: TaskRecord) = NotificationAction.createSimpleExpiring(WranglerBundle.message("setupService.action.retry")) {
        tasks.model.value.task(task.id)?.let { t -> tasks.scope.launch { runSetup(t, explicit = true) } }
    }

    private fun logAction(task: TaskRecord) = NotificationAction.create(WranglerBundle.message("setupService.action.showLog")) { e, n ->
        val project = e.project ?: ctx.projectFor(task.worktreePath) ?: return@create
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(logFile(task, ScriptContext.Event.SETUP))
            ?.let { FileEditorManager.getInstance(project).openFile(it, true) }
        n.expire()
    }

    companion object {
        private const val FOLLOW_MS = 300L
        /** The end of a long log is what matters (the error); the whole log stays on disk. */
        private const val CARD_TAIL = 64 * 1024

        /** [log] starts with `$ <command>` (see [run]); the rest is the script's output. */
        internal fun setupCardOf(log: String, status: ToolStatus, startedAt: Long, finishedAt: Long?): ChatItem.ToolCard {
            val first = log.substringBefore('\n')
            val command = first.removePrefix("$ ").takeIf { first.startsWith("$ ") }
            val output = (if (command != null) log.substringAfter('\n', "") else log).trim('\n')
            return ChatItem.ToolCard(
                key = "setup-$startedAt", id = "wrangler-setup", kind = "setup", title = command ?: WranglerBundle.message("setupService.card.title"),
                status = status, locations = emptyList(), output = output.ifEmpty { null }, diffs = emptyList(),
                startedAt = startedAt, finishedAt = finishedAt,
            )
        }

        /** The first line (the command) and the last [CARD_TAIL] bytes. */
        internal fun readTail(log: Path, max: Int = CARD_TAIL): String = runCatching {
            if (Files.size(log) <= max) return@runCatching io.github.mlehmoine.wrangler.util.TextFiles.read(log)
            // The command line, then the end, from a whole line: never half a UTF-8 character.
            io.github.mlehmoine.wrangler.util.TextFiles.firstLine(log) + "\n…\n" + io.github.mlehmoine.wrangler.util.TextFiles.tail(log, max.toLong())
        }.getOrDefault("")

        /**
         * What an approval covers: the command line, plus the SHA-256 of every file it names, exactly as the run finds
         * them: the command itself (`./setup.sh`) in the main checkout ([ScriptRunner] runs it from there), arguments
         * (`bash scripts/setup.sh`) in the task's [worktree], the script's working directory, where the agent can edit
         * them. A file a command reads by itself (`make setup` and its Makefile) isn't covered.
         */
        fun approvalKey(command: ScriptCommand, repo: Path, worktree: Path = repo): String {
            val hashes = command.argv.mapIndexedNotNull { i, arg ->
                if (arg.startsWith("-") || (i == 0 && !ScriptRunner.isPath(arg))) return@mapIndexedNotNull null
                val base = if (i == 0) repo else worktree
                val file = runCatching { base.resolve(arg).normalize() }.getOrNull()?.takeIf { Files.isRegularFile(it) }
                    ?: return@mapIndexedNotNull null
                val digest = runCatching { io.github.mlehmoine.wrangler.util.Hashes.sha256(file) }.getOrNull()
                    ?: return@mapIndexedNotNull null
                "sha256($i):$digest"
            }
            // Its own prefix: approvals of `.mcp.json` files are kept in the same set ("mcp\u0000…").
            return (listOf("script") + command.argv + hashes).joinToString("\u0000")
        }

        fun getInstance(project: Project): SetupService = WranglerProject.getInstance(project).context.setup
    }
}
