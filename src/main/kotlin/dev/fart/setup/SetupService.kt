package dev.fart.setup

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.fart.tasks.SetupState
import dev.fart.tasks.TaskRecord
import dev.fart.repo.FartProject
import dev.fart.repo.RepoContext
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

    /** Runs setup if configured. Returns true when the agent may start (no script, or it succeeded). */
    suspend fun runSetup(task: TaskRecord): Boolean {
        if (task.mainCheckout) return true
        val repo = tasks.repoRoot() ?: return false
        val command = tasks.setupCommand(tasks.config(repo)) ?: run {
            tasks.updateTask(task.id, touch = false) { setup = SetupState.SKIPPED }
            return true
        }
        if (!mayRun(command, task)) {
            tasks.updateTask(task.id, touch = false) { setup = SetupState.SKIPPED }
            return true
        }
        tasks.updateTask(task.id) { setup = SetupState.RUNNING }
        val result = run(task, command, ScriptContext.Event.SETUP, repo)
        tasks.updateTask(task.id) {
            setup = if (result.success) SetupState.OK else SetupState.FAILED
            if (result.success) info = result.info.toMutableMap()
        }
        if (!result.success) notify(task, "Setup failed for “${task.name}” (${describe(result)}). Log: ${logFile(task, ScriptContext.Event.SETUP)}")
        return result.success
    }

    /**
     * Runs teardown if configured and if setup ever ran under Fart (DESIGN §3.7, adopted worktrees).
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

    /** Trusted project + explicit approval of this exact command (re-asked when it changes). */
    private suspend fun mayRun(command: ScriptCommand, task: TaskRecord): Boolean {
        val project = ctx.projectFor(task.worktreePath) ?: return false
        if (!TrustedProjects.isProjectTrusted(project)) return false
        val key = command.argv.joinToString("\u0000")
        val state = tasks.settings()
        if (key in state.approvedScripts) return true
        val ok = withContext(Dispatchers.EDT) {
            Messages.showYesNoDialog(
                project,
                "This project asks Fart to run a worktree script:\n\n  ${command.argv.joinToString(" ")}\n\n" +
                    "It comes from the repository (.fart.json) and will run with your permissions. Allow?",
                "Run Project Script?",
                "Allow", "Don't Run", Messages.getWarningIcon(),
            ) == Messages.YES
        }
        if (ok) state.approvedScripts += key
        return ok
    }

    private fun describe(r: ScriptResult) = when {
        r.timedOut -> "timed out"
        r.exitCode == null -> "could not start"
        else -> "exit ${r.exitCode}"
    }

    private fun notify(task: TaskRecord, text: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("Fart")
            .createNotification(text, NotificationType.WARNING).notify(ctx.projectFor(task.worktreePath))
    }

    companion object {
        fun getInstance(project: Project): SetupService = FartProject.getInstance(project).context.setup
    }
}
