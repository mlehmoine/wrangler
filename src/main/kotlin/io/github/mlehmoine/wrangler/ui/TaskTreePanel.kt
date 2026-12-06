package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.util.childScope
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.tasks.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.DropMode
import javax.swing.JComponent
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.TransferHandler
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** The Wrangler tool window: folders and tasks (DESIGN §6.1). Swing, so it gets speed search, DataContext and popups natively. */
class TaskTreePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), UiDataProvider {
    private val service = TaskService.getInstance(project)
    private val view = WranglerViewState.getInstance(project)
    /** Set in a window opened on a linked worktree: only its task is shown. */
    private val scopedWorktree = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).scopedWorktree
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    private var wranglerModel = WranglerModel()
    private var rebuilding = false

    private val tree = object : Tree(treeModel) {
        override fun getToolTipText(event: MouseEvent): String? {
            val path = getPathForLocation(event.x, event.y) ?: return null
            return when (val item = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is TreeItem.Task -> TaskTooltip.html(item.task, wranglerModel)
                is TreeItem.UnmanagedWorktree -> "<html>${Html.escape(item.worktree.path)}<br>" + WranglerBundle.message("taskTreePanel.unmanaged.tooltip") + "</html>"
                // Detail lines quote the agent (its current tool call, its last reply): never HTML.
                is TreeItem.Detail -> Html.plain(item.line.text)
                else -> null
            }
        }
    }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION
        tree.cellRenderer = Renderer()
        // Lets the "working" spinner animate on its own timer instead of only when the row happens to repaint.
        tree.putClientProperty(com.intellij.ui.AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
        javax.swing.ToolTipManager.sharedInstance().registerComponent(tree)
        TreeSpeedSearch.installOn(tree, false) { path ->
            when (val o = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is TreeItem.Task -> o.task.name
                is TreeItem.Folder -> o.folder.name
                is TreeItem.UnmanagedWorktree -> o.worktree.path
                else -> ""
            }
        }
        PopupHandler.installPopupMenu(tree, "Wrangler.TaskPopup", "WranglerToolWindowPopup")
        installDoubleClick()
        installDragAndDrop()
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(e: TreeExpansionEvent) = onExpansion(e, true)
            override fun treeCollapsed(e: TreeExpansionEvent) = onExpansion(e, false)
        })

        val actions = com.intellij.ide.CommonActionsManager.getInstance()
        val expander = com.intellij.ide.DefaultTreeExpander(tree)
        val toolbarGroup = DefaultActionGroup().apply {
            add(ActionManager.getInstance().getAction("Wrangler.ToolWindow.Toolbar"))
            addSeparator()
            add(actions.createExpandAllAction(expander, tree))
            add(actions.createCollapseAllAction(expander, tree))
        }
        val toolbar = ActionManager.getInstance().createActionToolbar(ActionPlaces.TOOLWINDOW_TOOLBAR_BAR, toolbarGroup, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(ScrollPaneFactory.createScrollPane(tree, true))

        // The window's scope, not the repository's: this panel dies with its window.
        val uiScope = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).scope.childScope()
        uiScope.launch(Dispatchers.EDT) {
            service.model.combine(view.filter) { m, f -> m to f }.collect { (m, f) -> rebuild(m, f) }
        }
        // While an agent works, its detail row shows the turn's elapsed time: refresh it every second.
        uiScope.launch(Dispatchers.EDT) {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                if (wranglerModel.agents.values.any { it.state is io.github.mlehmoine.wrangler.agents.SessionState.Working }) rebuild(wranglerModel, view.filter.value)
            }
        }
        com.intellij.openapi.util.Disposer.register(parent) { uiScope.cancel() }
    }

    /** The visible rows as text, indented by depth (dev-only smoke check). */
    internal fun debugRows(): List<String> = (0 until tree.rowCount).map { row ->
        val path = tree.getPathForRow(row)
        val text = when (val o = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
            is TreeItem.Task -> o.task.name + " [" + wranglerModel.status(o.task).label + "]" + if (tree.isExpanded(path)) " ▾" else " ▸"
            is TreeItem.Detail -> o.line.kind.name + ": " + o.line.text
            is TreeItem.Folder -> "Folder " + o.folder.name
            else -> o.toString()
        }
        "  ".repeat(path.pathCount - 2) + text
    }

    // ---- Data for actions ---------------------------------------------------------------

    override fun uiDataSnapshot(sink: DataSink) {
        val items = tree.selectionPaths.orEmpty().mapNotNull { (it.lastPathComponent as? DefaultMutableTreeNode)?.userObject }
        sink[WranglerDataKeys.TASKS] = items.mapNotNull {
            when (it) {
                is TreeItem.Task -> it.task
                is TreeItem.Detail -> it.task   // a status row acts for its task
                else -> null
            }
        }.distinctBy { it.id }
        items.filterIsInstance<TreeItem.Folder>().singleOrNull()?.let { sink[WranglerDataKeys.FOLDER] = it.folder }
        items.filterIsInstance<TreeItem.UnmanagedWorktree>().singleOrNull()?.let { sink[WranglerDataKeys.UNMANAGED] = it.worktree }
    }

    // ---- Rebuild preserving selection ---------------------------------------------------

    /** The tree's nodes for [m]: folders → tasks → status details; unmanaged worktrees. */
    private fun buildNodes(m: WranglerModel, filter: TaskFilter): List<DefaultMutableTreeNode> {
        fun taskNode(t: io.github.mlehmoine.wrangler.tasks.TaskRecord) = DefaultMutableTreeNode(TreeItem.Task(t)).apply {
            TaskDetails.lines(t, m).forEachIndexed { i, line -> add(DefaultMutableTreeNode(TreeItem.Detail(t, i, line))) }
        }
        return TaskTreeModel.build(m, filter, scopedWorktree).map { item ->
            when (item) {
                is TreeItem.Folder -> DefaultMutableTreeNode(item).apply { item.tasks.forEach { add(taskNode(it)) } }
                is TreeItem.Task -> taskNode(item.task)
                is TreeItem.Unmanaged -> DefaultMutableTreeNode(item).apply { item.worktrees.forEach { add(DefaultMutableTreeNode(TreeItem.UnmanagedWorktree(it))) } }
                else -> DefaultMutableTreeNode(item)
            }
        }
    }

    /** Node keys in tree order with their depth: equal shapes can be updated in place. */
    private fun shape(nodes: List<DefaultMutableTreeNode>): List<String?> = nodes.flatMap { n ->
        TreeUtil.treeNodeTraverser(n).filter(DefaultMutableTreeNode::class.java).map { "${it.level}:${key(it.userObject)}" }.toList()
    }

    private fun rebuild(m: WranglerModel, filter: TaskFilter) {
        wranglerModel = m
        showEmptyState(noTasks = m.tasks.isEmpty())
        val nodes = buildNodes(m, filter)
        val current = (0 until root.childCount).map { root.getChildAt(it) as DefaultMutableTreeNode }
        rebuilding = true
        try {
            if (shape(nodes) == shape(current)) {
                // Same rows: swap in the new data and repaint them, keeping selection, expansion and scroll as they are.
                // (A full reload on every status update made the tree flicker and the spinner stutter.)
                val fresh = nodes.flatMap { TreeUtil.treeNodeTraverser(it).filter(DefaultMutableTreeNode::class.java).toList() }
                val old = current.flatMap { TreeUtil.treeNodeTraverser(it).filter(DefaultMutableTreeNode::class.java).toList() }
                old.zip(fresh).forEach { (o, n) ->
                    if (o.userObject != n.userObject) { o.userObject = n.userObject; treeModel.nodeChanged(o) }
                }
                return
            }
            val selected = tree.selectionPaths.orEmpty().mapNotNull { key((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject) }.toSet()
            root.removeAllChildren()
            nodes.forEach(root::add)
            treeModel.reload()
            // Folders as saved; tasks show their details unless the user hid them; the unmanaged group unless collapsed.
            TreeUtil.treeNodeTraverser(root).filter(DefaultMutableTreeNode::class.java).toList().forEach { node ->
                val expand = when (val o = node.userObject) {
                    is TreeItem.Folder -> o.folder.expanded
                    is TreeItem.Task -> o.task.id !in view.collapsedTasks && (node.parent as? DefaultMutableTreeNode)
                        ?.let { p -> (p.userObject as? TreeItem.Folder)?.folder?.expanded ?: true } ?: true
                    is TreeItem.Unmanaged -> !view.unmanagedCollapsed
                    else -> false
                }
                if (expand) tree.expandPath(TreePath(node.path))
            }
            val paths = TreeUtil.treeNodeTraverser(root).filter(DefaultMutableTreeNode::class.java)
                .filter { key(it.userObject) in selected }.map { TreePath(it.path) }.toList()
            if (paths.isNotEmpty()) tree.selectionPaths = paths.toTypedArray()
        } finally {
            rebuilding = false
        }
    }

    private var emptyStateNoTasks: Boolean? = null

    /** UI guidelines: an empty tool window helps to start. With tasks hidden by the filter, it says so instead. */
    private fun showEmptyState(noTasks: Boolean) {
        if (emptyStateNoTasks == noTasks) return
        emptyStateNoTasks = noTasks
        tree.emptyText.clear()
        if (noTasks) {
            tree.emptyText.appendText(WranglerBundle.message("taskTreePanel.empty.title"))
            tree.emptyText.appendSecondaryText(WranglerBundle.message("taskTreePanel.empty.newTask"),
                com.intellij.ui.SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { NewTaskDialog.show(project, null) }
            tree.emptyText.appendLine(WranglerBundle.message("taskTreePanel.empty.hint"))
        } else {
            tree.emptyText.appendText(WranglerBundle.message("taskTreePanel.empty.filtered"))
        }
    }

    private fun key(o: Any?): String? = when (o) {
        is TreeItem.Task -> "t:" + o.task.id
        is TreeItem.Folder -> "f:" + o.folder.id
        is TreeItem.UnmanagedWorktree -> "w:" + o.worktree.path
        is TreeItem.Detail -> "d:" + o.task.id + ":" + o.index + ":" + o.line.kind
        is TreeItem.Unmanaged -> "unmanaged"
        else -> null
    }

    private fun onExpansion(e: TreeExpansionEvent, expanded: Boolean) {
        if (rebuilding) return
        val o = (e.path.lastPathComponent as? DefaultMutableTreeNode)?.userObject
        when (o) {
            is TreeItem.Folder -> {
                service.setFolderExpanded(o.folder.id, expanded)
                // Opening a folder shows its tasks' details too, except those the user hid.
                if (expanded) (e.path.lastPathComponent as DefaultMutableTreeNode).children().toList()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .filter { (it.userObject as? TreeItem.Task)?.task?.id?.let { id -> id !in view.collapsedTasks } == true }
                    .forEach { tree.expandPath(TreePath(it.path)) }
            }
            is TreeItem.Task -> if (expanded) view.collapsedTasks.remove(o.task.id) else view.collapsedTasks.add(o.task.id)
            is TreeItem.Unmanaged -> view.unmanagedCollapsed = !expanded
            else -> {}
        }
    }

    // ---- Interaction --------------------------------------------------------------------

    private fun installDoubleClick() {
        object : com.intellij.ui.DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean = openSelected()
        }.installOn(tree)
        tree.registerKeyboardAction({ openSelected() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED)
    }

    private fun openSelected(): Boolean {
        val task = when (val o = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
            is TreeItem.Task -> o.task
            is TreeItem.Detail -> o.task
            else -> return false
        }
        io.github.mlehmoine.wrangler.ui.chat.ChatFiles.getInstance(project).open(task)
        return true
    }

    /** Drag tasks onto a folder to file them; onto empty space / an ungrouped task to ungroup. */
    private fun installDragAndDrop() {
        tree.dragEnabled = true
        tree.dropMode = DropMode.ON
        tree.transferHandler = object : TransferHandler() {
            override fun getSourceActions(c: JComponent) = MOVE
            override fun createTransferable(c: JComponent): Transferable? {
                val ids = tree.selectionPaths.orEmpty().mapNotNull {
                    ((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? TreeItem.Task)?.task?.id
                }
                return if (ids.isEmpty()) null else StringSelection(TASK_PREFIX + ids.joinToString(","))
            }
            override fun canImport(support: TransferSupport) = support.isDrop && support.isDataFlavorSupported(DataFlavor.stringFlavor)
            override fun importData(support: TransferSupport): Boolean {
                val text = runCatching { support.transferable.getTransferData(DataFlavor.stringFlavor) as String }.getOrNull() ?: return false
                if (!text.startsWith(TASK_PREFIX)) return false
                val ids = text.removePrefix(TASK_PREFIX).split(',')
                val target = (support.dropLocation as? JTree.DropLocation)?.path?.lastPathComponent as? DefaultMutableTreeNode
                val folderId = when (val o = target?.userObject) {
                    is TreeItem.Folder -> o.folder.id
                    is TreeItem.Task -> o.task.folderId
                    is TreeItem.Detail -> o.task.folderId   // a status line under a task: that task's folder
                    else -> null
                }
                service.moveTasksToFolder(ids, folderId)
                return true
            }
        }
    }

    private inner class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                is TreeItem.Folder -> {
                    icon = com.intellij.icons.AllIcons.Nodes.Folder
                    append(o.folder.name)
                    if (!expanded && o.tasks.isNotEmpty()) {
                        TaskStatus.mostUrgent(o.tasks.map { wranglerModel.status(it) })?.let { append("  "); append(it.label, SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                        append(" (${o.tasks.size})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
                is TreeItem.Task -> {
                    val t = o.task
                    icon = WranglerIcons.status(wranglerModel.status(t))
                    append(t.name)
                    if (t.mainCheckout) append("  " + WranglerBundle.message("taskTreePanel.mainBadge"), SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                    wranglerModel.agents[t.id]?.subagents?.size?.takeIf { it > 0 && !t.archived }?.let { n ->
                        append("  " + subagentCount(n), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    append("  " + TaskTreeModel.ago(t.lastUpdated), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is TreeItem.Unmanaged -> {
                    icon = com.intellij.icons.AllIcons.Vcs.Branch
                    append(WranglerBundle.message("taskTreePanel.unmanaged.group"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is TreeItem.Detail -> {
                    val line = o.line
                    icon = when (line.kind) {
                        DetailLine.Kind.WAITING -> com.intellij.icons.AllIcons.General.User
                        DetailLine.Kind.AGENT -> com.intellij.icons.AllIcons.Nodes.Console
                        DetailLine.Kind.SUBAGENT -> com.intellij.icons.AllIcons.Debugger.Threads
                        DetailLine.Kind.PLAN -> com.intellij.icons.AllIcons.Actions.ListFiles
                        DetailLine.Kind.REPLY -> com.intellij.icons.AllIcons.Toolwindows.ToolWindowMessages
                        DetailLine.Kind.GIT -> com.intellij.icons.AllIcons.Vcs.Branch
                        DetailLine.Kind.WARNING -> com.intellij.icons.AllIcons.General.Warning
                    }
                    val attrs = when (line.kind) {
                        DetailLine.Kind.WAITING -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                        DetailLine.Kind.WARNING -> SimpleTextAttributes.ERROR_ATTRIBUTES
                        else -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                    }
                    append(line.text, attrs)
                }
                is TreeItem.UnmanagedWorktree -> {
                    icon = com.intellij.icons.AllIcons.Nodes.Folder
                    append(o.worktree.branch ?: WranglerBundle.message("taskTreePanel.detached"))
                    append("  " + o.worktree.path, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                else -> {}
            }
        }
    }

    private companion object {
        const val TASK_PREFIX = "wrangler-tasks:"
    }
}
