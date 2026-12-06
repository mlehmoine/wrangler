package io.github.mlehmoine.wrangler.ui.chat

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ide.FileIconProvider
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.ui.WranglerIcons
import javax.swing.Icon
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.SwingConstants

/** Shown in place of the chat when it can't be created, so the IDE stays usable. */
class ChatErrorEditor(private val file: VirtualFile, error: Throwable) : UserDataHolderBase(), FileEditor {
    private val label = JBLabel(
        WranglerBundle.message("chatErrorEditor.message", com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(error.toString())),
        SwingConstants.CENTER,
    ).apply { border = JBUI.Borders.empty(24) }
    override fun getComponent(): JComponent = label
    override fun getPreferredFocusedComponent(): JComponent? = null
    override fun getName() = WranglerBundle.message("chatEditor.name")
    override fun getFile() = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

class ChatEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is ChatVirtualFile
    /**
     * Must never throw: if it does, FileEditorManager.openFile waits forever for the editor and freezes the IDE.
     * Any failure (e.g. a missing platform module) becomes an error panel in the tab instead.
     */
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = try {
        ChatEditor(project, file as ChatVirtualFile)
    } catch (e: Throwable) {
        if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
        logger<ChatEditorProvider>().error("Could not create the Wrangler chat editor", e)
        ChatErrorEditor(file, e)
    }
    override fun getEditorTypeId() = "wrangler-chat"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Tab title = task name (follows renames). */
class ChatTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? {
        if (file !is ChatVirtualFile) return null
        return TaskService.getInstance(project).model.value.task(file.taskId)?.name ?: file.name
    }
}

/** Tab icon = the task's status indicator. */
class ChatFileIconProvider : FileIconProvider {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
        if (file !is ChatVirtualFile || project == null) return null
        val model = TaskService.getInstance(project).model.value
        val task = model.task(file.taskId) ?: return null
        return WranglerIcons.status(model.status(task))
    }
}
