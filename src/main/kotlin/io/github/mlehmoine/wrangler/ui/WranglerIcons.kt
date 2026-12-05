package io.github.mlehmoine.wrangler.ui

import com.intellij.icons.AllIcons
import com.intellij.ui.AnimatedIcon
import io.github.mlehmoine.wrangler.tasks.TaskStatus
import javax.swing.Icon

/** Placeholder status icons from the platform set; DESIGN §5.2 calls for custom theme-aware SVGs later. */
object WranglerIcons {
    fun status(s: TaskStatus): Icon = when (s) {
        TaskStatus.NEEDS_YOU -> AllIcons.General.BalloonWarning
        TaskStatus.DONE_UNREAD -> AllIcons.General.BalloonInformation
        TaskStatus.WORKING -> AnimatedIcon.Default.INSTANCE
        TaskStatus.STALLED -> AllIcons.Actions.Pause
        TaskStatus.IDLE -> AllIcons.Actions.Checked
        TaskStatus.SETUP_FAILED -> AllIcons.General.Error
        TaskStatus.SETTING_UP -> AnimatedIcon.Default.INSTANCE
        TaskStatus.WARNING -> AllIcons.General.Warning
        TaskStatus.NO_AGENT -> AllIcons.Nodes.EmptyNode
        TaskStatus.ARCHIVED -> AllIcons.Actions.Cancel
    }
}
