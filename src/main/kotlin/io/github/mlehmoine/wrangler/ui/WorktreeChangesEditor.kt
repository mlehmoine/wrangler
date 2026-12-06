package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.util.childScope
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vcs.changes.ui.DefaultChangesTreeDiffPreviewHandler
import com.intellij.openapi.vcs.changes.ui.SimpleAsyncChangesBrowser
import com.intellij.openapi.vcs.changes.ui.TreeHandlerChangesTreeTracker
import com.intellij.openapi.vcs.changes.ui.TreeHandlerDiffRequestProcessor
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import io.github.mlehmoine.wrangler.git.CompareWith
import io.github.mlehmoine.wrangler.git.changes
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.tasks.TaskService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/** The editor tab listing a task's worktree changes: one per task and comparison, so reopening focuses it. */
class WorktreeChangesFile(val taskId: String, val against: CompareWith, name: String) :
    LightVirtualFile(name, PlainTextFileType.INSTANCE, "") {
    init { isWritable = false }
    override fun getPath(): String = "wrangler-changes://$taskId/${key(against)}"
    override fun toString() = "WorktreeChangesFile($taskId, $against)"

    companion object {
        fun key(against: CompareWith) = if (against is CompareWith.Base) "base" else "head"
    }
}

class WorktreeChangesEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is WorktreeChangesFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = WorktreeChangesEditor(project, file as WorktreeChangesFile)
    override fun getEditorTypeId() = "wrangler-worktree-changes"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * A task's worktree changes as IntelliJ shows a commit's: the changed files as a tree on the left, the diff of
 * the selected file on the right. Files load from git when the tab opens and on Refresh.
 */
class WorktreeChangesEditor(private val project: Project, private val file: WorktreeChangesFile) : UserDataHolderBase(), FileEditor {
    private val browser = SimpleAsyncChangesBrowser(project, false, true)
    private val preview = TreeHandlerDiffRequestProcessor("Wrangler.WorktreeChanges", browser.viewer, DefaultChangesTreeDiffPreviewHandler)
    private val scope = WranglerProject.getInstance(project).scope.childScope()
    private val status = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val refresh = JButton(WranglerBundle.message("worktreeChangesEditor.refresh"), AllIcons.Actions.Refresh)

    private val root = JPanel(BorderLayout()).apply {
        val header = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply { add(refresh); add(status) }
        add(header, BorderLayout.NORTH)
        add(OnePixelSplitter(false, 0.3f).apply {
            firstComponent = browser
            secondComponent = preview.component
        }, BorderLayout.CENTER)
        border = JBUI.Borders.empty()
    }

    /** What the tree was given to list (it builds itself asynchronously), and the status line: for tests and debugging. */
    @Volatile internal var shownChanges: List<com.intellij.openapi.vcs.changes.Change> = emptyList(); private set
    internal val treeRowCount: Int get() = browser.viewer.rowCount
    internal val statusText: String get() = status.text
    /** Completes when the latest load finishes (for tests). */
    @Volatile internal var loading: kotlinx.coroutines.Job? = null

    init {
        Disposer.register(this, preview)
        // Keeps the diff in step with the tree's selection, as in the commit and log views.
        TreeHandlerChangesTreeTracker(browser.viewer, preview, DefaultChangesTreeDiffPreviewHandler, true).track()
        browser.viewer.emptyText.text = WranglerBundle.message("worktreeChangesEditor.loading")
        refresh.addActionListener { reload() }
        reload()
    }

    /** Re-reads the changes from git; called on open, on Refresh, and when the tab is reopened. */
    fun reload() {
        val task = TaskService.getInstance(project).model.value.task(file.taskId) ?: run {
            status.text = WranglerBundle.message("worktreeChangesEditor.taskRemoved"); browser.setChangesToDisplay(emptyList()); return
        }
        refresh.isEnabled = false
        status.text = WranglerBundle.message("worktreeChangesEditor.reading")
        loading?.cancel()   // the newest reload wins
        loading = scope.launch(Dispatchers.IO) {
            val result = runCatching { TaskService.getInstance(project).ops.changes(Path.of(task.worktreePath), file.against) }
            // Finding each file in the VFS touches the disk: here, not on the EDT.
            val shown = result.mapCatching { WorktreeViews.toChanges(it) }
            withContext(Dispatchers.EDT) {
                refresh.isEnabled = true
                val changes = result.getOrElse {
                    status.text = WranglerBundle.message("worktreeChangesEditor.readFailed.status", it.message.orEmpty())
                    browser.viewer.emptyText.text = WranglerBundle.message("worktreeChangesEditor.readFailed.empty")
                    browser.setChangesToDisplay(emptyList())
                    return@withContext
                }
                val what = when (val a = file.against) {
                    is CompareWith.Base -> WranglerBundle.message("worktreeChangesEditor.what.sinceBase", changes.baseRef ?: a.base)
                    CompareWith.Head -> WranglerBundle.message("worktreeChangesEditor.what.uncommitted")
                }
                val n = changes.files.size
                status.text = WranglerBundle.message("worktreeChangesEditor.status", n, what) + " · ${task.worktreePath}"
                browser.viewer.emptyText.text = WranglerBundle.message("worktreeChangesEditor.noChanges", what)
                shownChanges = shown.getOrElse {
                    status.text = WranglerBundle.message("worktreeChangesEditor.showFailed", it.message.orEmpty())
                    return@withContext
                }
                browser.setChangesToDisplay(shownChanges)
                // Select the first file so its diff shows straight away.
                if (n > 0) TreeUtil.promiseSelectFirstLeaf(browser.viewer)
            }
        }
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent = browser.viewer
    override fun getName() = WranglerBundle.message("worktreeChangesEditor.name")
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    /** The tree runs coroutines of its own, which only [AsyncChangesTree.shutdown] ends. */
    override fun dispose() { scope.cancel(); browser.viewer.shutdown() }

    companion object {
        /** Opens (or focuses and refreshes) the task's changes tab. */
        fun open(project: Project, taskId: String, taskName: String, against: CompareWith) {
            val manager = FileEditorManager.getInstance(project)
            val key = "wrangler-changes://$taskId/${WorktreeChangesFile.key(against)}"
            val existing = manager.openFiles.filterIsInstance<WorktreeChangesFile>().firstOrNull { it.path == key }
            if (existing != null) {
                manager.openFile(existing, true)
                manager.getEditors(existing).filterIsInstance<WorktreeChangesEditor>().forEach { it.reload() }
                return
            }
            val title = when (against) {
                is CompareWith.Base -> WranglerBundle.message("worktreeChangesEditor.title.sinceBase", against.base, taskName)
                CompareWith.Head -> WranglerBundle.message("worktreeChangesEditor.title.uncommitted", taskName)
            }
            manager.openFile(WorktreeChangesFile(taskId, against, title), true)
        }
    }
}
