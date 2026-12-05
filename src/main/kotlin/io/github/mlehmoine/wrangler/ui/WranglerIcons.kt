package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.AnimatedIcon
import io.github.mlehmoine.wrangler.tasks.TaskStatus
import javax.swing.Icon

/** Task status indicators (DESIGN §5.2): Wrangler's own theme-aware SVGs (`_dark` variants for dark themes). */
object WranglerIcons {
    private fun load(name: String): Icon = IconLoader.getIcon("/icons/status/$name.svg", WranglerIcons::class.java)

    val NEEDS_YOU = load("needsYou")
    val DONE_UNREAD = load("doneUnread")
    val IDLE = load("idle")
    val STALLED = load("stalled")
    val SETUP_FAILED = load("setupFailed")
    val WARNING = load("warning")
    val NO_AGENT = load("noAgent")
    val ARCHIVED = load("archived")

    fun status(s: TaskStatus): Icon = when (s) {
        TaskStatus.NEEDS_YOU -> NEEDS_YOU
        TaskStatus.DONE_UNREAD -> DONE_UNREAD
        // Moving: the platform's spinner, which follows the theme and animates.
        TaskStatus.WORKING, TaskStatus.SETTING_UP -> AnimatedIcon.Default.INSTANCE
        TaskStatus.STALLED -> STALLED
        TaskStatus.IDLE -> IDLE
        TaskStatus.SETUP_FAILED -> SETUP_FAILED
        TaskStatus.WARNING -> WARNING
        TaskStatus.NO_AGENT -> NO_AGENT
        TaskStatus.ARCHIVED -> ARCHIVED
    }
}
