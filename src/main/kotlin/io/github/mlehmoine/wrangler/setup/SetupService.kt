package io.github.mlehmoine.wrangler.setup

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.repo.RepoContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Runs project setup/teardown scripts for tasks (DESIGN §3.7): only in trusted projects, only after
 * the user approved this exact command, with output saved to the task's log.
 *
 * TODO(M2): stream output into a Setup/Teardown card at the top of the task's chat.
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
        if (task.mainCheckout) {
            if (explicit) notify(task, "“${task.name}” works in the main checkout, which has no setup step.", NotificationType.INFORMATION)
            return true
        }
        val repo = tasks.repoRoot() ?: run {
            if (explicit) notify(task, "Setup didn't run for “${task.name}”: Wrangler couldn't find its repository.")
            return false
        }
        val config = tasks.config(repo)
        val command = tasks.setupCommand(config) ?: run {
            tasks.updateTask(task.id, touch = false) { setup = SetupState.SKIPPED }
            if (explicit) notify(task, "Setup didn't run for “${task.name}”: " + whyNoScript(repo))
            return true
        }
        when (val permission = permission(command, task, repo, config)) {
            Permission.ALLOWED -> {}
            else -> {
                tasks.updateTask(task.id, touch = false) { setup = SetupState.SKIPPED }
                if (explicit) notify(task, "Setup didn't run for “${task.name}”: " + when (permission) {
                    Permission.UNTRUSTED -> "the project isn't trusted, and Wrangler runs repository scripts only in trusted projects."
                    else -> "you chose not to run ${command.argv.joinToString(" ")}."
                })
                return true
            }
        }
        tasks.updateTask(task.id) { setup = SetupState.RUNNING }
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
        if (!result.success) notify(task, "Setup for “${task.name}” ${describe(result)}." +
            (missingScript(command, repo)?.let { " $it doesn't exist in the main checkout." } ?: "") +
            " Log: ${logFile(task, ScriptContext.Event.SETUP)}")
        else if (explicit) notify(task, "Setup finished for “${task.name}”." +
            (result.info.takeIf { it.isNotEmpty() }?.let { " Reported: " + it.entries.joinToString(", ") { (k, v) -> "$k=$v" } } ?: ""),
            NotificationType.INFORMATION)
        return result.success
    }

    /**
     * Why no setup script is configured. `.wrangler.json` is read from the main checkout, so it disappears when the main
     * checkout switches to a branch that doesn't have it, which is easy to miss.
     */
    private suspend fun whyNoScript(repo: Path): String {
        val file = WranglerConfig.file(repo)
        if (file == null) {
            val branch = runCatching { tasks.ops.currentBranch(repo) }.getOrNull()
            return "no ${WranglerConfig.FILE_NAME} in the main checkout ($repo" + (branch?.let { ", on branch $it" } ?: "") + "). " +
                "Wrangler reads the setup script from the main checkout, so the branch checked out there must contain ${WranglerConfig.FILE_NAME}."
        }
        val error = runCatching { WranglerConfig.load(repo) }.exceptionOrNull()
        if (error != null) return "${file.fileName} in the main checkout is invalid: ${error.message}"
        return "${file.fileName} in the main checkout has no \"worktree\": { \"setup\": … } entry."
    }

    /**
     * Runs teardown if configured and if setup ever ran under Wrangler (DESIGN §3.7, adopted worktrees).
     * Returns null on success / nothing to do, else why it didn't succeed (see [io.github.mlehmoine.wrangler.tasks.TaskRemover.Result.TeardownFailed]).
     */
    suspend fun runTeardown(task: TaskRecord): String? {
        if (task.mainCheckout || task.setup !in setOf(SetupState.OK, SetupState.FAILED)) return null
        val repo = tasks.repoRoot() ?: return "didn't run: Wrangler couldn't find the repository"
        val config = tasks.config(repo)
        val command = tasks.teardownCommand(config) ?: return null
        when (permission(command, task, repo, config)) {
            Permission.ALLOWED -> {}
            Permission.UNTRUSTED -> return "didn't run: the project isn't trusted"
            Permission.DECLINED -> return "didn't run: you chose not to run it"
        }
        val result = run(task, command, ScriptContext.Event.TEARDOWN, repo)
        return if (result.success) null else describe(result)
    }

    private suspend fun run(task: TaskRecord, command: ScriptCommand, event: ScriptContext.Event, repo: Path): ScriptResult {
        val dir = tasks.taskDir(task.id)
        Files.createDirectories(dir)
        val log = logFile(task, event)
        val ctx = ScriptContext(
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
        Files.writeString(log, "$ ${command.argv.joinToString(" ")}\n")
        val result = try {
            ScriptRunner(repo).run(command, ctx, log)
        } catch (e: java.io.IOException) {
            appendLog(log, "\nFailed to start: ${e.message}\n")
            return ScriptResult(null, emptyMap())
        }
        appendLog(log, "\n[exit ${result.exitCode}]\n")
        return result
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
        val source = if (command == config.setup || command == config.teardown) "the repository (${config.fileName})" else "your Wrangler settings"
        val ok = withContext(Dispatchers.EDT) {
            Messages.showYesNoDialog(
                project,
                "This project asks Wrangler to run a worktree script:\n\n  ${command.argv.joinToString(" ")}\n\n" +
                    "It comes from $source and will run with your permissions. Allow?",
                "Run Project Script?",
                "Allow", "Don't Run", Messages.getWarningIcon(),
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

    private fun describe(r: ScriptResult) = if (r.exitCode == null) "could not start" else "failed (exit ${r.exitCode})"

    private fun notify(task: TaskRecord, text: String, type: NotificationType = NotificationType.WARNING) {
        NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            // Notifications are HTML; task names can come from ticket titles.
            .createNotification(com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text), type).notify(ctx.projectFor(task.worktreePath))
    }

    companion object {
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
                val digest = runCatching { java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)) }.getOrNull()
                    ?: return@mapIndexedNotNull null
                "sha256($i):" + digest.joinToString("") { "%02x".format(it) }
            }
            return (command.argv + hashes).joinToString("\u0000")
        }

        fun getInstance(project: Project): SetupService = WranglerProject.getInstance(project).context.setup
    }
}
