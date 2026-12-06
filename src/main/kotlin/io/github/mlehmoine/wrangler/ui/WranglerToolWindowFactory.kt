package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import io.github.mlehmoine.wrangler.repo.WranglerRepos

class WranglerToolWindowFactory : ToolWindowFactory, DumbAware {
    /** Only in git repositories, where Wrangler has tasks (UI guidelines: no tool window where it isn't relevant). */
    override suspend fun isApplicableAsync(project: Project) = WranglerRepos.getInstance().location(project) != null

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = TaskTreePanel(project, toolWindow.disposable)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, null, false))
    }
}
