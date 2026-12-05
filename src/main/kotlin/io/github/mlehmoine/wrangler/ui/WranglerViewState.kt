package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.MutableStateFlow

@Service(Service.Level.PROJECT)
class WranglerViewState(private val project: Project) {
    val filter = MutableStateFlow(TaskFilter.ACTIVE)

    /** Tasks whose status details the user hid with the caret; the rest show them. */
    val collapsedTasks: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Whether the user collapsed the Unmanaged worktrees group; saved with the project. */
    var unmanagedCollapsed: Boolean
        get() = properties.getBoolean(UNMANAGED_COLLAPSED, false)
        set(value) = properties.setValue(UNMANAGED_COLLAPSED, value, false)

    private val properties get() = com.intellij.ide.util.PropertiesComponent.getInstance(project)

    companion object {
        private const val UNMANAGED_COLLAPSED = "wrangler.unmanagedWorktrees.collapsed"

        fun getInstance(project: Project): WranglerViewState = project.getService(WranglerViewState::class.java)
    }
}
