package io.github.mlehmoine.wrangler.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.ui.AnActionButton
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.JBUI
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.AcpJsonAgents
import io.github.mlehmoine.wrangler.agents.Availability
import io.github.mlehmoine.wrangler.agents.RegistryAgentAdapter
import io.github.mlehmoine.wrangler.agents.registry.AcpRegistry
import io.github.mlehmoine.wrangler.agents.registry.RegistryAgent
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** Settings → Tools → Wrangler → Agents: the agents a task can use, besides the built-in Claude Code. */
class AgentsConfigurable : Configurable {
    private sealed interface Row {
        data object Builtin : Row
        data class Registry(val id: String) : Row
        data class Custom(val bean: WranglerSettings.CustomAgentBean) : Row
        data class AcpJson(val name: String, val command: String) : Row
    }

    private val model = CollectionListModel<Row>()
    private val list = JBList(model)
    private var panel: JComponent? = null

    override fun getDisplayName() = WranglerBundle.message("agentsConfigurable.displayName")

    override fun createComponent(): JComponent {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = Renderer()
        list.emptyText.text = WranglerBundle.message("agentsConfigurable.empty")
        val decorated = ToolbarDecorator.createDecorator(list)
            .setAddAction { button -> showAddPopup(button) }
            .setEditAction { edit() }
            .setEditActionUpdater { list.selectedValue is Row.Custom }
            .setRemoveAction { remove() }
            .setRemoveActionUpdater { list.selectedValue.let { it is Row.Registry || it is Row.Custom } }
            .disableUpDownActions()
            .createPanel()
        object : com.intellij.ui.DoubleClickListener() {
            override fun onDoubleClick(event: java.awt.event.MouseEvent): Boolean { if (list.selectedValue is Row.Custom) edit(); return true }
        }.installOn(list)
        return panel {
            row {
                text(WranglerBundle.message("agentsConfigurable.intro", AcpRegistry.PAGE), maxLineLength = 90) { BrowserUtil.browse(it.url) }
            }
            row { cell(decorated).align(AlignX.FILL).align(AlignY.FILL) }.resizableRow()
            row {
                comment(WranglerBundle.message("agentsConfigurable.registryComment"))
            }
        }.also { panel = it }
    }

    private fun showAddPopup(button: com.intellij.ui.AnActionButton) {
        val choices = listOf(WranglerBundle.message("agentsConfigurable.add.fromRegistry"), WranglerBundle.message("agentsConfigurable.add.custom"))
        val step = object : BaseListPopupStep<String>(null, choices) {
            override fun onChosen(selectedValue: String, finalChoice: Boolean): PopupStep<*>? {
                doFinalStep { if (selectedValue == choices[0]) addFromRegistry() else addCustom() }
                return FINAL_CHOICE
            }
        }
        val popup = JBPopupFactory.getInstance().createListPopup(step)
        button.preferredPopupPoint?.let { popup.show(it) } ?: popup.showInCenterOf(list)
    }

    private fun addFromRegistry() {
        val have = model.items.filterIsInstance<Row.Registry>().map { it.id }.toSet()
        val dialog = RegistryDialog(list, have)
        if (!dialog.showAndGet()) return
        dialog.chosen().forEach { model.add(insertIndex(Row.Registry::class.java), Row.Registry(it.id)) }
    }

    private fun addCustom() {
        val names = names()
        val dialog = CustomAgentDialog(list, null) { it in names }
        if (!dialog.showAndGet()) return
        model.add(insertIndex(Row.Custom::class.java), Row.Custom(dialog.result()))
    }

    private fun edit() {
        val row = list.selectedValue as? Row.Custom ?: return
        val names = names() - row.bean.name
        val dialog = CustomAgentDialog(list, row.bean) { it in names }
        if (!dialog.showAndGet()) return
        model.setElementAt(Row.Custom(dialog.result()), list.selectedIndex)
    }

    private fun remove() {
        val i = list.selectedIndex
        if (list.selectedValue is Row.Registry || list.selectedValue is Row.Custom) model.remove(i)
    }

    private fun names() = model.items.filterIsInstance<Row.Custom>().map { it.bean.name }.toSet()

    /** Keeps the groups in order: built-in, registry, custom, acp.json. */
    private fun insertIndex(kind: Class<out Row>): Int {
        val order = listOf(Row.Builtin::class.java, Row.Registry::class.java, Row.Custom::class.java, Row.AcpJson::class.java)
        val rank = order.indexOf(kind)
        return model.items.indexOfFirst { order.indexOf(it.javaClass) > rank }.takeIf { it >= 0 } ?: model.size
    }

    private fun rows(state: WranglerSettings.State): List<Row> =
        listOf(Row.Builtin) +
            state.registryAgents.map { Row.Registry(it) } +
            state.customAgents.map { Row.Custom(it.copy()) } +
            AcpJsonAgents.load().map { Row.AcpJson(it.name, (listOf(it.command.command) + it.command.args).joinToString(" ")) }

    private fun registryIds() = model.items.filterIsInstance<Row.Registry>().map { it.id }
    private fun customs() = model.items.filterIsInstance<Row.Custom>().map { it.bean }

    override fun isModified(): Boolean {
        val s = WranglerSettings.getInstance().state
        return registryIds() != s.registryAgents || customs().map(::key) != s.customAgents.map(::key)
    }

    override fun apply() {
        val s = WranglerSettings.getInstance().state
        s.registryAgents = registryIds().toMutableList()
        s.customAgents = customs().map { it.copy() }.toMutableList()
    }

    override fun reset() {
        availability.clear()
        model.replaceAll(rows(WranglerSettings.getInstance().state))
    }

    override fun disposeUIResources() { panel = null }

    private fun key(b: WranglerSettings.CustomAgentBean) = listOf(b.name, b.command, b.args, b.env)

    /** Checked once per agent, not on every repaint: it looks through PATH. */
    private val availability = HashMap<String, Availability>()

    private inner class Renderer : ColoredListCellRenderer<Row>() {
        override fun customizeCellRenderer(list: JList<out Row>, value: Row?, index: Int, selected: Boolean, hasFocus: Boolean) {
            when (value) {
                Row.Builtin -> { icon = AllIcons.Nodes.Plugin; append("Claude Code"); append("   " + WranglerBundle.message("agentsConfigurable.builtIn"), SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                is Row.Registry -> {
                    icon = AllIcons.Nodes.PpLib
                    val agent = AcpRegistry.getInstance().find(value.id)
                    append(agent?.name ?: value.id)
                    append("   ACP Registry" + (agent?.let { " · ${it.version}" } ?: ""), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    (availability.getOrPut(value.id) { RegistryAgentAdapter(value.id).availability() } as? Availability.Unavailable)?.let {
                        append("   " + it.reason, SimpleTextAttributes.ERROR_ATTRIBUTES)
                    }
                }
                is Row.Custom -> {
                    icon = AllIcons.Nodes.Console
                    append(value.bean.name)
                    append("   " + (listOf(value.bean.command) + value.bean.args).joinToString(" "), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is Row.AcpJson -> {
                    icon = AllIcons.FileTypes.Json
                    append(value.name)
                    append("   acp.json · ${value.command}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                null -> {}
            }
        }
    }
}

/** Picks agents from the ACP Registry, refreshing the list first. */
private class RegistryDialog(parent: JComponent, private val have: Set<String>) : DialogWrapper(parent, true) {
    private val model = CollectionListModel<RegistryAgent>()
    private val list = JBList(model)
    private val search = SearchTextField(false)
    private val status = com.intellij.ui.components.JBLabel()
    private var all: List<RegistryAgent> = emptyList()
    /** Until the registry has answered. */
    private var loading = true
    /** Checked once per agent, not on every repaint: it looks through PATH. */
    private val availability = HashMap<String, Availability>()

    init {
        title = WranglerBundle.message("registryDialog.title")
        setOKButtonText(WranglerBundle.message("registryDialog.ok"))
        list.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        list.cellRenderer = object : ColoredListCellRenderer<RegistryAgent>() {
            override fun customizeCellRenderer(list: JList<out RegistryAgent>, value: RegistryAgent?, index: Int, selected: Boolean, hasFocus: Boolean) {
                value ?: return
                append(value.name)
                append("  ${value.version}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                value.description?.let { append("   $it", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
                (availability.getOrPut(value.id) { RegistryAgentAdapter(value.id) { value }.availability() } as? Availability.Unavailable)?.let { append("   " + it.reason, SimpleTextAttributes.ERROR_ATTRIBUTES) }
            }
        }
        list.addListSelectionListener { isOKActionEnabled = !list.isSelectionEmpty }
        search.addDocumentListener(object : DocumentAdapter() { override fun textChanged(e: DocumentEvent) = filter() })
        isOKActionEnabled = false
        show(AcpRegistry.getInstance().agents())
        status.text = WranglerBundle.message("registryDialog.updating")
        ApplicationManager.getApplication().executeOnPooledThread {
            val fresh = runCatching { AcpRegistry.getInstance().refresh() }
            ApplicationManager.getApplication().invokeLater({
                loading = false
                fresh.onSuccess { show(it); status.text = "" }
                    .onFailure { filter(); status.text = if (all.isEmpty()) WranglerBundle.message("registryDialog.loadFailed", it.message.toString())
                        else WranglerBundle.message("registryDialog.updateFailed", it.message.toString()) }
            }, ModalityState.any()) { isDisposed }   // the dialog may be closed by then
        }
        init()
    }

    private fun show(agents: List<RegistryAgent>) {
        all = agents.filter { it.id !in have && it.id !in AcpRegistry.HIDDEN }.sortedBy { it.name.lowercase() }
        filter()
    }

    private fun filter() {
        val q = search.text.trim().lowercase()
        model.replaceAll(all.filter { q.isEmpty() || q in it.name.lowercase() || q in it.id || q in it.description.orEmpty().lowercase() })
        list.emptyText.text = if (all.isEmpty() && loading) WranglerBundle.message("registryDialog.loading") else WranglerBundle.message("registryDialog.noMatch")
    }

    fun chosen(): List<RegistryAgent> = list.selectedValuesList

    override fun getPreferredFocusedComponent(): JComponent = search

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(search, BorderLayout.NORTH)
        add(JBScrollPane(list).apply { preferredSize = Dimension(JBUI.scale(720), JBUI.scale(420)) }, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
    }
}

/** Adds or edits an agent started from a command line. */
private class CustomAgentDialog(
    parent: JComponent,
    existing: WranglerSettings.CustomAgentBean?,
    private val nameTaken: (String) -> Boolean,
) : DialogWrapper(parent, true) {
    private val name = JBTextField(existing?.name.orEmpty())
    private val command = JBTextField(existing?.command.orEmpty())
    private val args = JBTextField(existing?.args?.let(ParametersListUtil::join).orEmpty())
    private val env = JBTextArea(existing?.env?.entries?.joinToString("\n") { (k, v) -> "$k=$v" }.orEmpty(), 4, 40)

    init {
        title = if (existing == null) WranglerBundle.message("customAgentDialog.titleAdd") else WranglerBundle.message("customAgentDialog.titleEdit")
        init()
    }

    override fun createCenterPanel(): JComponent = panel {
        row(WranglerBundle.message("customAgentDialog.name")) { cell(name).align(AlignX.FILL).focused() }
        row(WranglerBundle.message("customAgentDialog.command")) {
            cell(command).align(AlignX.FILL)
                .comment(WranglerBundle.message("customAgentDialog.command.comment"))
        }
        row(WranglerBundle.message("customAgentDialog.args")) { cell(args).align(AlignX.FILL).comment(WranglerBundle.message("customAgentDialog.args.comment")) }
        row(WranglerBundle.message("customAgentDialog.env")) { cell(JBScrollPane(env)).align(AlignX.FILL).comment(WranglerBundle.message("customAgentDialog.env.comment")) }
    }

    override fun doValidateAll(): List<com.intellij.openapi.ui.ValidationInfo> = listOfNotNull(
        when {
            name.text.isBlank() -> com.intellij.openapi.ui.ValidationInfo(WranglerBundle.message("customAgentDialog.validation.nameEmpty"), name)
            nameTaken(name.text.trim()) -> com.intellij.openapi.ui.ValidationInfo(WranglerBundle.message("customAgentDialog.validation.nameTaken"), name)
            else -> null
        },
        if (command.text.isBlank()) com.intellij.openapi.ui.ValidationInfo(WranglerBundle.message("customAgentDialog.validation.commandEmpty"), command) else null,
        env.text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(it) }
            ?.let { com.intellij.openapi.ui.ValidationInfo(WranglerBundle.message("customAgentDialog.validation.envLine", it), env) },
    )

    fun result() = WranglerSettings.CustomAgentBean().also { b ->
        b.name = name.text.trim()
        b.command = command.text.trim()
        b.args = ParametersListUtil.parse(args.text).toMutableList()
        b.env = env.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .associateTo(linkedMapOf()) { it.substringBefore('=') to it.substringAfter('=') }
    }
}
