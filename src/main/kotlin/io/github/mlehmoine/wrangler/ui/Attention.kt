package io.github.mlehmoine.wrangler.ui

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.WindowManager
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.repo.RepoContext
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskStatus
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.ui.chat.ChatFiles
import io.github.mlehmoine.wrangler.ui.chat.ChatVirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DESIGN §5.4: a balloon (and, if chosen, a system notification) when a task starts needing you, finishes a turn, or
 * stalls. Not for the chat you're looking at, and at most one per task every [MIN_GAP_MS]. One per repository.
 */
class AttentionNotifier internal constructor(private val ctx: RepoContext) {
    private val started = AtomicBoolean()
    private var last: Map<String, TaskStatus>? = null
    /** When each task's last balloon was shown. Read and written on the EDT only. */
    private val lastNotified = HashMap<String, Long>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        ctx.scope.launch {
            ctx.tasks.model.collect { model ->
                val now = statuses(model)
                val changed = transitions(last, now)
                last = now
                changed.forEach { (taskId, status) -> launch { notifyLater(taskId, status) } }
            }
        }
    }

    /** After a moment, so a turn that ends while you watch is marked read first, and only if it still applies. */
    private suspend fun notifyLater(taskId: String, status: TaskStatus) {
        delay(SETTLE_MS)
        val settings = WranglerSettings.getInstance().state
        if (!settings.notify) return
        val model = ctx.tasks.model.value
        val task = model.task(taskId) ?: return
        if (task.archived || model.status(task) != status) return
        withContext(Dispatchers.EDT) {
            if (chatInView(taskId)) return@withContext
            // Only balloons actually shown count towards the gap: one dropped above mustn't silence the next.
            val now = System.currentTimeMillis()
            if (now - (lastNotified[taskId] ?: 0) < MIN_GAP_MS) return@withContext
            lastNotified[taskId] = now
            val project = ctx.projectFor(task.worktreePath) ?: return@withContext
            val text = message(task, status, model)
            NotificationGroupManager.getInstance().getNotificationGroup("Wrangler")
                .createNotification(StringUtil.escapeXmlEntities(task.name), StringUtil.escapeXmlEntities(text),
                    if (status == TaskStatus.DONE_UNREAD) NotificationType.INFORMATION else NotificationType.WARNING)
                .addAction(NotificationAction.createSimpleExpiring(WranglerBundle.message("attention.action.openChat")) {
                    ctx.tasks.model.value.task(taskId)?.let { ChatFiles.getInstance(project).open(it) }
                })
                // They come often: one click turns them off (Settings → Tools → Wrangler turns them back on).
                .addAction(NotificationAction.createSimpleExpiring(WranglerBundle.message("attention.action.dontShowAgain")) {
                    WranglerSettings.getInstance().state.notify = false
                })
                .notify(project)
            if (settings.systemNotify && !ApplicationManager.getApplication().isActive)
                com.intellij.ui.SystemNotifications.getInstance().notify("Wrangler", task.name, text)
        }
    }

    companion object {
        private const val MIN_GAP_MS = 30_000L
        private const val SETTLE_MS = 500L
        val ATTENTION = setOf(TaskStatus.NEEDS_YOU, TaskStatus.DONE_UNREAD, TaskStatus.STALLED)

        fun statuses(model: WranglerModel): Map<String, TaskStatus> =
            model.tasks.filter { !it.archived }.associate { it.id to model.status(it) }

        /**
         * Tasks that have just entered a status that wants you. Nothing on the first look ([old] null: the IDE just
         * started), nor for a task seen for the first time.
         */
        fun transitions(old: Map<String, TaskStatus>?, new: Map<String, TaskStatus>): List<Pair<String, TaskStatus>> {
            if (old == null) return emptyList()
            return new.filter { (id, s) -> s in ATTENTION && id in old && old[id] != s }.map { it.key to it.value }
        }

        fun message(task: TaskRecord, status: TaskStatus, model: WranglerModel): String {
            val agent = model.agents[task.id]
            return when (status) {
                TaskStatus.NEEDS_YOU -> agent?.error?.let { WranglerBundle.message("attention.agentFailed", it) }
                    ?: agent?.activity?.removePrefix(TaskDetails.approvalPrefix())?.let { WranglerBundle.message("attention.needsApproval", it) }
                    ?: WranglerBundle.message("attention.needsAttention")
                TaskStatus.DONE_UNREAD -> agent?.lastReply?.let { WranglerBundle.message("attention.finishedReply", it) } ?: WranglerBundle.message("attention.finished")
                TaskStatus.STALLED -> WranglerSettings.getInstance().state.stallMinutes.toString().let { minutes ->
                    agent?.activity?.let { WranglerBundle.message("attention.stalledWithActivity", minutes, it) } ?: WranglerBundle.message("attention.stalled", minutes)
                }
                else -> status.label
            }
        }

        /** The task's chat is the selected tab of the IDE window you're using. Call on the EDT. */
        fun chatInView(taskId: String): Boolean = ProjectManager.getInstance().openProjects.any { p ->
            !p.isDisposed && WindowManager.getInstance().getFrame(p)?.isActive == true &&
                FileEditorManager.getInstance(p).selectedFiles.any { it is ChatVirtualFile && it.taskId == taskId }
        }
    }
}

/** For the status bar: "2 need you · 1 stalled · 3 working", or null when there's nothing to say. */
object AttentionSummary {
    fun of(statuses: Collection<TaskStatus>): String? {
        fun n(s: TaskStatus) = statuses.count { it == s }
        val parts = listOfNotNull(
            n(TaskStatus.NEEDS_YOU).takeIf { it > 0 }?.let { WranglerBundle.message("attentionSummary.needAttention", it) },
            n(TaskStatus.STALLED).takeIf { it > 0 }?.let { WranglerBundle.message("attentionSummary.stalled", it) },
            n(TaskStatus.DONE_UNREAD).takeIf { it > 0 }?.let { WranglerBundle.message("attentionSummary.done", it) },
            (n(TaskStatus.WORKING) + n(TaskStatus.SETTING_UP)).takeIf { it > 0 }?.let { WranglerBundle.message("attentionSummary.working", it) },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

internal fun Project.wranglerToolWindow() = com.intellij.openapi.wm.ToolWindowManager.getInstance(this).getToolWindow("Wrangler")
