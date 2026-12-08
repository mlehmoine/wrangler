package io.github.mlehmoine.wrangler.ui.chat

import androidx.compose.runtime.mutableStateOf
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.EditorTextField
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.actions.WranglerActions
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.agents.SessionMode
import io.github.mlehmoine.wrangler.agents.SessionModes
import io.github.mlehmoine.wrangler.agents.SessionModel
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import org.jetbrains.jewel.bridge.JewelComposePanel
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke

/**
 * A task's chat (DESIGN §6.2/§6.3): Swing outside (header, prompt box), Compose/Jewel transcript inside.
 * No Swing is nested inside Compose.
 */
class ChatEditor(private val project: Project, private val file: ChatVirtualFile) : UserDataHolderBase(), FileEditor {
    private val taskId = file.taskId
    private val sessions = SessionManager.getInstance(project)
    private val tasks = TaskService.getInstance(project)
    private val chat = sessions.chat(taskId)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    /** Compose reads this; updated from the session flow at most ~30×/s (DESIGN §6.3 throttling). */
    private val chatState = mutableStateOf(chat.state.value)

    private val title = JBLabel().apply { font = JBUI.Fonts.label().asBold() }
    private val subtitle = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val statusLabel = JBLabel()
    private val modeCombo = ComboBox<SessionMode>().apply {
        renderer = textListCellRenderer { it?.name ?: "" }
        toolTipText = WranglerBundle.message("chatEditor.mode.tooltip")
    }
    private var updatingModes = false
    /** Effort (thinking) level; the levels depend on the model, and the menu hides when the model has none. */
    private val effortCombo = ComboBox<SessionModel>().apply {
        // Closed, it reads "Effort: High"; the open list shows just the level names.
        renderer = object : com.intellij.ui.SimpleListCellRenderer<SessionModel>() {
            override fun customize(list: javax.swing.JList<out SessionModel>, value: SessionModel?, index: Int, selected: Boolean, hasFocus: Boolean) {
                text = when {
                    value == null -> ""
                    index == -1 -> WranglerBundle.message("chatEditor.effort.selected", value.name)
                    else -> value.name
                }
            }
        }
    }
    /** The model in use (or that the next session starts with); any offered model can be picked at any time. */
    private val modelCombo = ComboBox<SessionModel>().apply {
        renderer = textListCellRenderer { it?.label ?: "" }
        toolTipText = WranglerBundle.message("chatEditor.model.tooltip")
    }
    /** Which agent the next session uses; switchable only while no agent is running. */
    private val agentCombo = ComboBox<Pair<String, String>>().apply {
        renderer = textListCellRenderer { it?.second ?: "" }
        toolTipText = WranglerBundle.message("chatEditor.agent.tooltip")
    }
    /** The agent's login, e.g. "Claude Team"; warns when it isn't a subscription login. */
    private val accountLabel = JBLabel()
    private var updatingAgents = false
    private val prompt = EditorTextField("", project, PlainTextFileType.INSTANCE).apply {
        setOneLineMode(false)
        setPlaceholder(WranglerBundle.message("chatEditor.prompt.placeholder"))
        setShowPlaceholderWhenFocused(true)
        addSettingsProvider { it.settings.isUseSoftWraps = true; it.setVerticalScrollbarVisible(true) }
    }
    private val history = PromptHistory()
    private val sendButton = JButton(WranglerBundle.message("chatEditor.button.send"), AllIcons.Actions.Execute)
    private val stopButton = JButton(WranglerBundle.message("chatEditor.button.interrupt"), AllIcons.Actions.Suspend)

    private val root = JPanel(BorderLayout())

    /** Focus moving into this chat (the message box, the transcript) means you're reading it. */
    internal val focusWatcher = java.beans.PropertyChangeListener { e ->
        val owner = e.newValue as? java.awt.Component ?: return@PropertyChangeListener
        if (javax.swing.SwingUtilities.isDescendingFrom(owner, root)) markReadIfUnread()
    }

    private var lastSession: SessionState? = null


    init {
        val header = JPanel(BorderLayout())
        header.border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBUI.CurrentTheme.ToolWindow.headerBorderBackground()), JBUI.Borders.empty(6, 10))
        // The controls wrap onto more rows when the chat is narrow (e.g. two chats split side by side), leaving
        // the title some room; one fixed row would make the chat's minimum width the whole row (#11).
        val controls = WrappingRow(hgap = 6) {
            val insets = header.insets
            root.width - insets.left - insets.right - JBUI.scale(MIN_TITLE_WIDTH)
        }
        header.apply {
            add(JPanel(BorderLayout()).apply { isOpaque = false; add(title, BorderLayout.NORTH); add(subtitle, BorderLayout.SOUTH) }, BorderLayout.CENTER)
            add(controls.apply {
                isOpaque = false
                add(accountLabel); add(statusLabel); add(agentCombo); add(modelCombo); add(effortCombo); add(modeCombo)
                add(button(WranglerBundle.message("chatEditor.button.openInIde"), AllIcons.Actions.MoveToWindow) { task()?.let { WranglerActions.openInIde(project, it) } })
                add(button(WranglerBundle.message("chatEditor.button.terminal"), AllIcons.Nodes.Console) { task()?.let { WranglerActions.openTerminal(project, it) } })
                add(button(WranglerBundle.message("chatEditor.button.uncommittedChanges"), AllIcons.Actions.Diff) {
                    task()?.let { io.github.mlehmoine.wrangler.ui.WorktreeViews.showChanges(project, it, io.github.mlehmoine.wrangler.git.CompareWith.Head) }
                })
                add(button(WranglerBundle.message("chatEditor.button.branchHistory"), AllIcons.Vcs.History) { task()?.let { io.github.mlehmoine.wrangler.ui.WorktreeViews.showBranchHistory(project, it) } })
                add(button(WranglerBundle.message("chatEditor.button.newSession"), AllIcons.General.Add) { sessions.newSession(taskId) })
                add(button(WranglerBundle.message("chatEditor.button.stopAgent"), AllIcons.Actions.Cancel) { sessions.stop(taskId) })
            }, BorderLayout.EAST)
        }

        val transcript = JewelComposePanel {
            ChatTranscript(
                state = chatState.value,
                onPermission = { requestId, optionId -> sessions.answerPermission(taskId, requestId, optionId) },
                onOpenPath = ::openPath,
            )
        }

        val promptPanel = JPanel(BorderLayout(6, 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBUI.CurrentTheme.ToolWindow.headerBorderBackground()), JBUI.Borders.empty(6, 10))
            add(prompt, BorderLayout.CENTER)
            add(JPanel(BorderLayout(0, 4)).apply { isOpaque = false; add(sendButton, BorderLayout.NORTH); add(stopButton, BorderLayout.SOUTH) }, BorderLayout.EAST)
        }
        prompt.preferredSize = JBUI.size(400, 80)

        root.add(header, BorderLayout.NORTH)
        // Without this, the chat's minimum width is its widest row, and the editor splitter can't shrink it.
        root.minimumSize = JBUI.size(MIN_WIDTH, 0)
        root.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = controls.revalidate()
        })
        root.add(transcript, BorderLayout.CENTER)
        root.add(promptPanel, BorderLayout.SOUTH)

        sendButton.addActionListener { send() }
        stopButton.addActionListener { sessions.interrupt(taskId) }
        agentCombo.addActionListener {
            @Suppress("UNCHECKED_CAST")
            if (!updatingAgents) (agentCombo.selectedItem as? Pair<String, String>)?.let { sessions.setAgent(taskId, it.first) }
        }
        reloadAgents()
        modeCombo.addActionListener {
            if (!updatingModes) (modeCombo.selectedItem as? SessionMode)?.let { sessions.setMode(taskId, it.id) }
        }
        modelCombo.addActionListener {
            if (!updatingModes) (modelCombo.selectedItem as? SessionModel)?.let { sessions.setModel(taskId, it.id) }
        }
        effortCombo.addActionListener {
            if (!updatingModes) (effortCombo.selectedItem as? SessionModel)?.let { sessions.setEffort(taskId, it.id) }
        }
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = send()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), prompt)
        // Up on the first line recalls earlier messages; elsewhere Up and Down move the caret as usual.
        historyKey(KeyEvent.VK_UP, { onFirstLine() }) { recallOlder() }
        historyKey(KeyEvent.VK_DOWN, { history.browsing && onLastLine() }) { recallNewer() }
        prompt.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = updateButtons(chatState.value)
        }, this)

        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("focusOwner", focusWatcher)
        @OptIn(FlowPreview::class)
        scope.launch { chat.state.sample(33).collect { s -> chatState.value = s; updateFromChat(s) } }
        // Only this task's record: other tasks' refreshes don't concern the header.
        scope.launch { tasks.model.map { it.task(taskId) }.distinctUntilChanged().collect { updateHeader(it) } }
        updateFromChat(chat.state.value)
    }

    private fun task(): TaskRecord? = tasks.model.value.task(taskId)

    /** Built-in agents plus ~/.jetbrains/acp.json entries; re-read when the tab is shown. */
    private fun reloadAgents() {
        val agents = io.github.mlehmoine.wrangler.agents.AgentRegistry.all().map { it.id to it.displayName }
        val current = task()?.agentId ?: agents.firstOrNull()?.first
        updatingAgents = true
        try {
            agentCombo.removeAllItems()
            agents.forEach(agentCombo::addItem)
            agentCombo.selectedItem = agents.firstOrNull { it.first == current } ?: agents.firstOrNull()
        } finally {
            updatingAgents = false
        }
    }

    private fun send() {
        val text = prompt.text.trim()
        if (text.isEmpty() || chatState.value.session.busy) return
        prompt.text = ""
        history.reset()
        sessions.send(taskId, text)
    }

    private fun historyKey(key: Int, enabled: () -> Boolean, run: () -> Unit) = object : DumbAwareAction() {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        // Disabled, the key goes on to the editor.
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = enabled() }
        override fun actionPerformed(e: AnActionEvent) = run()
    }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(key, 0)), prompt)

    private fun onFirstLine() = prompt.editor?.let { it.caretModel.visualPosition.line == 0 } ?: false
    private fun onLastLine() = prompt.editor?.let { it.caretModel.visualPosition.line >= it.offsetToVisualPosition(it.document.textLength).line } ?: false

    internal fun recallOlder() {
        // Shown with the caret on its first line, so Up again goes on further back.
        val text = history.older(PromptHistory.sent(chat.state.value.items), prompt.text) ?: return
        show(text, text.indexOf('\n').let { if (it < 0) text.length else it })
    }

    internal fun recallNewer() {
        val text = history.newer(PromptHistory.sent(chat.state.value.items)) ?: return
        show(text, text.length)
    }

    private fun show(text: String, caret: Int) {
        prompt.text = text
        prompt.editor?.caretModel?.moveToOffset(caret)
    }

    internal val promptText get() = prompt.text

    /**
     * The mode can be chosen at any time: while an agent runs the menu shows its live mode; otherwise it shows
     * the mode the next session will start in (this chat's choice, else the default from Settings).
     */
    private fun updateModes(s: ChatState) {
        updatingModes = true
        try {
            val running = s.session.running
            sync(modeCombo, sessions.availableModes(taskId, s),
                if (running && s.currentMode != null) s.currentMode else sessions.preferredMode(taskId)) { it.id }
            modeCombo.toolTipText = if (running) WranglerBundle.message("chatEditor.mode.tooltip") else WranglerBundle.message("chatEditor.mode.tooltipNotRunning")

            val model = sync(modelCombo, sessions.availableModels(taskId, s),
                if (running && s.currentModel != null) s.currentModel else sessions.preferredModel(taskId) ?: "default") { it.id }
            modelCombo.toolTipText = listOfNotNull(
                if (running) WranglerBundle.message("chatEditor.model.tooltip") else WranglerBundle.message("chatEditor.model.tooltipNotRunning"),
                model?.description?.takeIf { model.id != "default" },
            ).joinToString(": ")

            sync(effortCombo, sessions.availableEfforts(taskId, s),
                if (running && s.currentEffort != null) s.currentEffort else sessions.preferredEffort(taskId) ?: "default") { it.id }
            effortCombo.toolTipText = if (running) WranglerBundle.message("chatEditor.effort.tooltip") else WranglerBundle.message("chatEditor.effort.tooltipNotRunning")
        } finally {
            updatingModes = false
        }
    }

    /** Shows [items] in [combo] (refilled only when they changed), selects the one with [selectedId], hides it when empty. */
    private fun <T> sync(combo: ComboBox<T>, items: List<T>, selectedId: String?, id: (T) -> String): T? {
        if ((0 until combo.itemCount).map { combo.getItemAt(it) } != items) { combo.removeAllItems(); items.forEach(combo::addItem) }
        val selected = items.firstOrNull { id(it) == selectedId }
        combo.selectedItem = selected
        combo.isVisible = items.isNotEmpty()
        return selected
    }

    /** Whether you can see this chat: its tab is showing in the IDE window you're using. */
    private fun inView(): Boolean = root.isShowing && javax.swing.SwingUtilities.getWindowAncestor(root)?.isActive == true

    /** Marks the task read, but only when it's unread, so focus changes don't churn the task list. */
    private fun markReadIfUnread() {
        val model = tasks.model.value
        val t = model.task(taskId) ?: return
        if (model.status(t) == io.github.mlehmoine.wrangler.tasks.TaskStatus.DONE_UNREAD) tasks.markRead(taskId)
    }

    private fun updateFromChat(s: ChatState) {
        // A turn that finishes while you're looking at the chat has been seen: don't flag it unread.
        if (lastSession?.busy == true && s.session is SessionState.Idle && inView()) {
            scope.launch {
                // The finished-turn time is recorded as the event is handled; mark read after it.
                kotlinx.coroutines.delay(100)
                if (inView()) markReadIfUnread()
            }
        }
        val sessionChanged = lastSession != s.session
        lastSession = s.session
        updateModes(s)
        agentCombo.isEnabled = !s.session.running
        // The label comes from the agent: escaped, so it can't be HTML.
        accountLabel.text = s.account?.let { a ->
            io.github.mlehmoine.wrangler.ui.Html.plain(when {
                !a.authenticated -> WranglerBundle.message("chatEditor.account.notLoggedIn")
                a.subscription -> a.label
                else -> WranglerBundle.message("chatEditor.account.notSubscription", a.label, a.kind)
            })
        } ?: ""
        accountLabel.foreground = if (s.account?.let { it.subscription && it.authenticated } == false) JBUI.CurrentTheme.Label.warningForeground() else UIUtil.getContextHelpForeground()
        accountLabel.toolTipText = s.account?.let { if (it.subscription) WranglerBundle.message("chatEditor.account.tooltipSubscription") else WranglerBundle.message("chatEditor.account.tooltipNotSubscription") }
        statusLabel.text = when (val st = s.session) {
            SessionState.NotStarted -> WranglerBundle.message("chatEditor.status.notStarted")
            SessionState.Starting -> WranglerBundle.message("chatEditor.status.starting")
            SessionState.Working -> WranglerBundle.message("chatEditor.status.working")
            SessionState.AwaitingPermission -> WranglerBundle.message("chatEditor.status.needsAttention")
            SessionState.Idle -> WranglerBundle.message("chatEditor.status.idle")
            is SessionState.Ended -> when (st.reason) {
                EndReason.STOPPED -> WranglerBundle.message("chatEditor.status.agentStopped")
                EndReason.EXITED -> WranglerBundle.message("chatEditor.status.agentExited")
                EndReason.FAILED -> WranglerBundle.message("chatEditor.status.agentFailed")
            }
        } + (s.usage?.let { "  ·  " + WranglerBundle.message("chatEditor.status.tokens", "%,d".format(it.usedTokens)) + (it.cost?.let { c -> " · $c" } ?: "") } ?: "")
        statusLabel.foreground = if (s.session is SessionState.AwaitingPermission) JBUI.CurrentTheme.Label.warningForeground() else UIUtil.getLabelForeground()
        updateButtons(s)
        // The tab's title and icon follow the session's state; not every streamed token.
        if (sessionChanged) ChatFiles.getInstance(project).updatePresentation(taskId)
    }

    private fun updateButtons(s: ChatState) {
        sendButton.isEnabled = !s.session.busy && prompt.text.isNotBlank()
        stopButton.isEnabled = s.session is SessionState.Working || s.session is SessionState.AwaitingPermission
    }

    private fun updateHeader(t: TaskRecord?) {
        if (t == null) { title.text = WranglerBundle.message("chatEditor.title.taskRemoved"); return }
        updateModes(chatState.value)
        // Names and branches are text, never HTML (a label renders "<html>…" as HTML).
        title.text = io.github.mlehmoine.wrangler.ui.Html.plain(if (t.mainCheckout) WranglerBundle.message("chatEditor.title.mainCheckout", t.name) else t.name)
        val parts = mutableListOf(t.branch.ifEmpty { WranglerBundle.message("chatEditor.subtitle.detached") })
        t.ticketId?.let { parts += it }
        t.info.forEach { (k, v) -> parts += "$k=$v" }
        chatState.value.title?.let { parts += WranglerBundle.message("chatEditor.subtitle.title", it) }
        subtitle.text = io.github.mlehmoine.wrangler.ui.Html.plain(parts.joinToString("  ·  "))
        subtitle.toolTipText = t.worktreePath
        ChatFiles.getInstance(project).updatePresentation(taskId)
    }

    /** File paths in messages and tool cards open in the task's worktree (DESIGN §6.2). */
    private fun openPath(path: String) {
        val t = task() ?: return
        val p = runCatching { Path.of(t.worktreePath).resolve(path) }.getOrNull() ?: return   // absolute paths stay as they are
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(p) ?: return
        OpenFileDescriptor(project, vf).navigate(true)
    }

    private fun button(text: String, icon: javax.swing.Icon, onClick: () -> Unit) = JButton(icon).apply {
        toolTipText = text
        isBorderPainted = false
        isContentAreaFilled = false
        addActionListener { onClick() }
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent = prompt
    override fun getName() = WranglerBundle.message("chatEditor.name")
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun selectNotify() { tasks.markRead(taskId); if (!chatState.value.session.running) reloadAgents() }
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("focusOwner", focusWatcher)
        scope.cancel()
    }

    private companion object {
        /** The narrowest the chat lets the editor splitter make it. */
        const val MIN_WIDTH = 200
        /** Room kept for the title before the header controls wrap. */
        const val MIN_TITLE_WIDTH = 120
    }
}
