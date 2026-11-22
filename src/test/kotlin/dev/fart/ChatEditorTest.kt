package dev.fart

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.fart.agents.AgentEvent
import dev.fart.agents.SessionManager
import dev.fart.tasks.TaskRecord
import dev.fart.tasks.TaskService
import dev.fart.ui.chat.ChatEditor
import dev.fart.ui.chat.ChatEditorProvider
import dev.fart.ui.chat.ChatFiles

/** Builds the real chat editor headlessly (Swing frame + Compose panel) and feeds it events. */
class ChatEditorTest : BasePlatformTestCase() {
    fun testEditorBuildsAndShowsEvents() {
        val service = TaskService.getInstance(project)
        val task = TaskRecord().apply { id = "t_chat"; name = "Chat test"; worktreePath = myFixture.tempDirPath; branch = "main" }
        service.importLegacy(dev.fart.tasks.FartState().also { it.tasks += task })
        val file = ChatFiles.getInstance(project).file(task)
        assertTrue(ChatEditorProvider().accept(project, file))
        val editor = ChatEditorProvider().createEditor(project, file) as ChatEditor
        Disposer.register(testRootDisposable, editor)
        assertNotNull(editor.component)

        val chat = SessionManager.getInstance(project).chat(task.id)
        chat.accept(AgentEvent.UserMessage("hello"))
        chat.accept(AgentEvent.TurnStarted())
        chat.accept(AgentEvent.AssistantDelta("m1", "Hi **there**"))
        chat.accept(AgentEvent.TurnEnded("end_turn"))
        assertEquals(2, chat.state.value.items.size)
    }

    fun testFocusInTheChatMarksAFinishedTurnRead() {
        val service = TaskService.getInstance(project)
        val task = TaskRecord().apply { id = "t_read_${System.nanoTime()}"; name = "Read"; worktreePath = myFixture.tempDirPath; branch = "main"; lastRead = 1 }
        service.importLegacy(dev.fart.tasks.FartState().also { it.tasks += task })
        val editor = ChatEditorProvider().createEditor(project, ChatFiles.getInstance(project).file(task)) as ChatEditor
        Disposer.register(testRootDisposable, editor)
        // The agent finished a turn after you last read the chat.
        service.setAgentStatus(task.id, dev.fart.agents.AgentStatus(dev.fart.agents.SessionState.Idle, lastTurnEndedAt = System.currentTimeMillis()))
        fun status() = service.model.value.let { m -> m.status(m.task(task.id)!!) }
        assertEquals(dev.fart.tasks.TaskStatus.DONE_UNREAD, status())

        // Focus elsewhere changes nothing; focus moving into the chat (e.g. its message box) marks it read.
        editor.focusWatcher.propertyChange(java.beans.PropertyChangeEvent(this, "focusOwner", null, javax.swing.JPanel()))
        assertEquals(dev.fart.tasks.TaskStatus.DONE_UNREAD, status())
        Thread.sleep(2)
        editor.focusWatcher.propertyChange(java.beans.PropertyChangeEvent(this, "focusOwner", null, editor.preferredFocusedComponent))
        assertEquals(dev.fart.tasks.TaskStatus.IDLE, status())
    }
}
