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
        val command = tasks.setupCommand(tasks.config(repo)) ?: run {
            tasks.updateTask(task.id, touch = false) { setup = SetupState.SKIPPED }
            if (explicit) notify(task, "Setup didn't run for “${task.name}”: " + whyNoScript(repo))
            return true
        }
        when (val permission = permission(command, task)) {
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
        val result = run(task, command, ScriptContext.Event.SETUP, repo)
        tasks.updateTask(task.id) {
            setup = if (result.success) SetupState.OK else SetupState.FAILED
            if (result.success) info = result.info.toMutableMap()
        }
        if (!result.success) notify(task, "Setup failed for “${task.name}” (${describe(result)})." +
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
     * Returns null on success / nothing to do, else the exit code (-1 for not run / timed out).
     */
    suspend fun runTeardown(task: TaskRecord): Int? {
        if (task.mainCheckout || task.setup !in setOf(SetupState.OK, SetupState.FAILED)) return null
        val repo = tasks.repoRoot() ?: return -1
        val command = tasks.teardownCommand(tasks.config(repo)) ?: return null
        if (!mayRun(command, task)) return -1
        val result = run(task, command, ScriptContext.Event.TEARDOWN, repo)
        return if (result.success) null else (result.exitCode ?: -1)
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
        Files.newBufferedWriter(log, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING).use { w ->
            w.write("$ ${command.argv.joinToString(" ")}\n")
            return try {
                ScriptRunner(repo).run(command, ctx) { line -> synchronized(w) { w.write(line); w.newLine(); w.flush() } }
                    .also { w.write("\n[exit ${it.exitCode}]\n") }
            } catch (e: java.io.IOException) {
                w.write("\nFailed to start: ${e.message}\n")
                ScriptResult(null, emptyMap())
            }
        }
    }

    private enum class Permission { ALLOWED, UNTRUSTED, DECLINED }

    private suspend fun mayRun(command: ScriptCommand, task: TaskRecord): Boolean = permission(command, task) == Permission.ALLOWED

    /** Trusted project + explicit approval of this exact command (re-asked when it changes). */
    private suspend fun permission(command: ScriptCommand, task: TaskRecord): Permission {
        val project = ctx.projectFor(task.worktreePath) ?: return Permission.UNTRUSTED
        if (!TrustedProjects.isProjectTrusted(project)) return Permission.UNTRUSTED
        val key = command.argv.joinToString("\u0000")
        val state = tasks.settings()
        if (key in state.approvedScripts) return Permission.ALLOWED
        val ok = withContext(Dispatchers.EDT) {
            Messages.showYesNoDialog(
                project,
                "This project asks Wrangler to run a worktree script:\n\n  ${command.argv.joinToString(" ")}\n\n" +
                    "It comes from the repository (.wrangler.json) and will run with your permissions. Allow?",
                "Run Project Script?",
                "Allow", "Don't Run", Messages.getWarningIcon(),
            ) == Messages.YES
        }
        if (ok) state.approvedScripts += key
        return if (ok) Permission.ALLOWED else Permission.DECLINED
    }

    /** The script's path when it names a file (not a bare command on PATH) that isn't there. */
    private fun missingScript(command: ScriptCommand, repo: Path): Path? {
        val exe = command.argv.first()
        if (!exe.contains('/') && !exe.contains('\\')) return null
        return repo.resolve(exe).normalize().takeIf { !Files.exists(it) }
    }

    private fun describe(r: ScriptResult) = when {
        r.timedOut -> "timed out"
        r.exitCode == null -> "could not start"
        else -> "exit ${r.exitCode}"
    }

    private fun notify(task: TaskRecord, text: String, type: NotificationType = NotificationType.WARNING) {
        NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
            .createNotification(text, type).notify(ctx.projectFor(task.worktreePath))
    }

    companion object {
        fun getInstance(project: Project): SetupService = WranglerProject.getInstance(project).context.setup
    }
}
