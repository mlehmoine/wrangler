package io.github.mlehmoine.wrangler

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.ui.chat.ChatEditor
import io.github.mlehmoine.wrangler.ui.chat.ChatEditorProvider
import io.github.mlehmoine.wrangler.ui.chat.ChatFiles

/** Builds the real chat editor headlessly (Swing frame + Compose panel) and feeds it events. */
class ChatEditorTest : BasePlatformTestCase() {
    fun testEditorBuildsAndShowsEvents() {
        val service = TaskService.getInstance(project)
        val task = TaskRecord().apply { id = "t_chat"; name = "Chat test"; worktreePath = myFixture.tempDirPath; branch = "main" }
        service.importTasks(io.github.mlehmoine.wrangler.tasks.WranglerState().also { it.tasks += task })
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

        // Up in the message box brings the message back.
        editor.recallOlder()
        assertEquals("hello", editor.promptText)
        editor.recallNewer()
        assertEquals("", editor.promptText)
    }

    fun testFocusInTheChatMarksAFinishedTurnRead() {
        val service = TaskService.getInstance(project)
        val task = TaskRecord().apply { id = "t_read_${System.nanoTime()}"; name = "Read"; worktreePath = myFixture.tempDirPath; branch = "main"; lastRead = 1 }
        service.importTasks(io.github.mlehmoine.wrangler.tasks.WranglerState().also { it.tasks += task })
        val editor = ChatEditorProvider().createEditor(project, ChatFiles.getInstance(project).file(task)) as ChatEditor
        Disposer.register(testRootDisposable, editor)
        // The agent finished a turn after you last read the chat.
        service.setAgentStatus(task.id, io.github.mlehmoine.wrangler.agents.AgentStatus(io.github.mlehmoine.wrangler.agents.SessionState.Idle, lastTurnEndedAt = System.currentTimeMillis()))
        fun status() = service.model.value.let { m -> m.status(m.task(task.id)!!) }
        assertEquals(io.github.mlehmoine.wrangler.tasks.TaskStatus.DONE_UNREAD, status())

        // Focus elsewhere changes nothing; focus moving into the chat (e.g. its message box) marks it read.
        editor.focusWatcher.propertyChange(java.beans.PropertyChangeEvent(this, "focusOwner", null, javax.swing.JPanel()))
        assertEquals(io.github.mlehmoine.wrangler.tasks.TaskStatus.DONE_UNREAD, status())
        Thread.sleep(2)
        editor.focusWatcher.propertyChange(java.beans.PropertyChangeEvent(this, "focusOwner", null, editor.preferredFocusedComponent))
        assertEquals(io.github.mlehmoine.wrangler.tasks.TaskStatus.IDLE, status())
    }
}
