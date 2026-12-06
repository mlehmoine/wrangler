package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBList
import com.intellij.ui.components.fields.ExtendableTextComponent
import com.intellij.ui.components.fields.ExtendableTextField
import java.awt.Dimension
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/**
 * A text field for a branch (or any ref) whose dropdown filters as you type: typing shows only the
 * [choices] containing the text (case-insensitive). ↓/↑ move through the list, Enter picks, Esc closes;
 * the arrow button shows every branch. Free text is still accepted, for tags and commits.
 */
class BranchPickerField(private val choices: List<String>, initial: String) : ExtendableTextField(initial) {
    private val listModel = CollectionListModel(choices)
    private val list = JBList(listModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = WranglerBundle.message("branchPickerField.noMatches")
        visibleRowCount = 12
    }
    private var popup: JBPopup? = null
    private var settingText = false

    /** What the dropdown currently lists. */
    internal val shown: List<String> get() = listModel.items

    init {
        addExtension(ExtendableTextComponent.Extension.create(AllIcons.General.ArrowDown, AllIcons.General.ArrowDown, WranglerBundle.message("branchPickerField.showAll")) {
            if (popup?.isVisible == true) hidePopup() else { filter(""); showPopup() }
        })
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (settingText) return
                filter(text)
                showPopup()
            }
        })
        // A KeyListener runs before key bindings, so consuming here keeps Enter/Esc from closing the dialog.
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val open = popup?.isVisible == true
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> { if (open) move(+1) else { filter(""); showPopup() }; e.consume() }
                    KeyEvent.VK_UP -> if (open) { move(-1); e.consume() }
                    KeyEvent.VK_ENTER -> if (open) { list.selectedValue?.let(::choose) ?: hidePopup(); e.consume() }
                    KeyEvent.VK_ESCAPE -> if (open) { hidePopup(); e.consume() }
                }
            }
        })
        addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) = hidePopup()
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                list.locationToIndex(e.point).takeIf { it >= 0 }?.let { choose(listModel.getElementAt(it)) }
            }
        })
    }

    /**
     * Lists the choices containing [query], case-insensitive; all of them when it's blank. Selects an exact match, else
     * the first that starts with it, so Enter after typing a whole branch name keeps that branch.
     */
    internal fun filter(query: String) {
        val q = query.trim()
        val shown = if (q.isEmpty()) choices else choices.filter { it.contains(q, ignoreCase = true) }
        listModel.replaceAll(shown)
        if (shown.isNotEmpty()) list.selectedIndex = bestMatch(shown, q)
    }

    private fun move(delta: Int) {
        if (listModel.size == 0) return
        val i = ((list.selectedIndex.coerceAtLeast(0) + delta) % listModel.size + listModel.size) % listModel.size
        list.selectedIndex = i
        list.ensureIndexIsVisible(i)
    }

    private fun choose(value: String) {
        settingText = true
        try { text = value } finally { settingText = false }
        hidePopup()
    }

    private fun showPopup() {
        if (!isShowing || !isEnabled) return
        popup?.takeIf { it.isVisible }?.let { return }
        val scroll = ScrollPaneFactory.createScrollPane(list, true)
        scroll.preferredSize = Dimension(width, list.preferredScrollableViewportSize.height + 4)
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(scroll, null)
            .setRequestFocus(false)
            .setFocusable(false)
            .setCancelOnClickOutside(true)
            .setResizable(false)
            .createPopup()
            .also { it.showUnderneathOf(this) }
    }

    private fun hidePopup() {
        popup?.cancel()
        popup = null
    }
}

/** Index in [shown] that Enter picks for [query]: exact match, else first prefix match, else the first. */
internal fun bestMatch(shown: List<String>, query: String): Int =
    shown.indexOf(query).takeIf { it >= 0 }
        ?: shown.indexOfFirst { it.startsWith(query, ignoreCase = true) }.takeIf { it >= 0 }
        ?: 0
