package dev.fart.ui

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.MutableStateFlow

@Service(Service.Level.PROJECT)
class FartViewState {
    val filter = MutableStateFlow(TaskFilter.ACTIVE)

    /** Tasks whose status details the user hid with the caret; the rest show them. */
    val collapsedTasks: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    companion object {
        fun getInstance(project: Project): FartViewState = project.getService(FartViewState::class.java)
    }
}
