package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.repo.WranglerRepos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.event.MouseEvent

/** DESIGN §5.4: `2 need you · 3 working` in the status bar, nothing when no task needs a look; a click opens the task list. */
class WranglerStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = WranglerStatusBarWidget.ID
    override fun getDisplayName() = WranglerBundle.message("wranglerStatusBarWidget.displayName")
    /** Only in git repositories, where Wrangler has tasks. */
    override fun isAvailable(project: Project) = WranglerRepos.getInstance().location(project) != null
    override fun createWidget(project: Project): StatusBarWidget = WranglerStatusBarWidget(project)
}

class WranglerStatusBarWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    @Volatile private var summary: String? = null
    private var job: Job? = null

    override fun ID() = ID
    override fun getPresentation() = this

    override fun install(statusBar: StatusBar) {
        val window = WranglerProject.getInstance(project)
        job = window.scope.launch {
            window.context.tasks.model
                .map { m -> AttentionSummary.of(m.tasks.filter { !it.archived }.map { m.status(it) }) }
                .distinctUntilChanged()
                .collect { s ->
                    summary = s
                    withContext(Dispatchers.EDT) { statusBar.updateWidget(ID) }
                }
        }
    }

    override fun getText(): String = summary.orEmpty()
    override fun getTooltipText() = WranglerBundle.message("wranglerStatusBarWidget.tooltip")
    override fun getAlignment() = Component.CENTER_ALIGNMENT
    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { project.wranglerToolWindow()?.show() }

    override fun dispose() { job?.cancel() }

    companion object {
        const val ID = "Wrangler.Tasks"
    }
}
