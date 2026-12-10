package io.github.mlehmoine.wrangler

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.tasks.WranglerState

/** A long, quiet command makes the chat Stalled even though Claude Code sends an empty update for it every 30 seconds. */
class StallTest : BasePlatformTestCase() {
    private lateinit var task: TaskRecord
    private val sessions get() = SessionManager.getInstance(project)

    override fun setUp() {
        super.setUp()
        task = TaskRecord().apply { id = "t_stall_${System.nanoTime()}"; name = "Stall"; worktreePath = myFixture.tempDirPath; agentId = "fake" }
        TaskService.getInstance(project).importTasks(WranglerState().also { it.tasks += task })
    }

    fun testEmptyToolUpdatesAreNotProgress() {
        val chat = sessions.chat(task.id)
        chat.accept(AgentEvent.SessionStarted("s1", "fake"))
        chat.accept(AgentEvent.TurnStarted())
        chat.accept(AgentEvent.ToolCallStarted("tool1", "execute", "Terminal"))
        chat.accept(AgentEvent.ToolCallUpdated("tool1", title = "scripts/quiet.sh"))
        chat.accept(AgentEvent.ToolCallUpdated("tool1", status = ToolStatus.IN_PROGRESS))
        val started = chat.lastEventAt
        // The agent's keep-alives while the command runs: nothing new, so the stall timer keeps running.
        repeat(3) {
            Thread.sleep(5)
            chat.accept(AgentEvent.ToolCallUpdated("tool1"))
            chat.accept(AgentEvent.ToolCallUpdated("tool1", status = ToolStatus.IN_PROGRESS, title = "scripts/quiet.sh"))
        }
        assertEquals(started, chat.lastEventAt)

        sessions.checkStalls(started + 59_000, minutes = 1)
        assertFalse(chat.stalled)
        sessions.checkStalls(started + 60_000, minutes = 1)
        assertTrue(chat.stalled)
        assertTrue(TaskService.getInstance(project).model.value.agents[task.id]!!.stalled)

        // Another empty update doesn't clear it; the command finishing does.
        chat.accept(AgentEvent.ToolCallUpdated("tool1"))
        assertTrue(chat.stalled)
        chat.accept(AgentEvent.ToolCallUpdated("tool1", status = ToolStatus.COMPLETED))
        assertFalse(chat.stalled)
        assertFalse(TaskService.getInstance(project).model.value.agents[task.id]!!.stalled)
        assertTrue(chat.lastEventAt > started)
    }

    fun testNewOutputIsProgress() {
        val chat = sessions.chat(task.id)
        chat.accept(AgentEvent.SessionStarted("s1", "fake"))
        chat.accept(AgentEvent.TurnStarted())
        chat.accept(AgentEvent.ToolCallStarted("tool1", "execute", "Terminal"))
        val started = chat.lastEventAt
        Thread.sleep(5)
        chat.accept(AgentEvent.ToolCallUpdated("tool1", output = "building…"))
        assertTrue(chat.lastEventAt > started)
    }

    /** #18: the first keep-alive moves the card from pending to in progress with empty output; that's not progress either. */
    fun testFirstKeepAliveIsNotProgress() {
        val chat = sessions.chat(task.id)
        chat.accept(AgentEvent.SessionStarted("s1", "fake"))
        chat.accept(AgentEvent.TurnStarted())
        chat.accept(AgentEvent.ToolCallStarted("tool1", "execute", "scripts/quiet.sh"))
        val started = chat.lastEventAt
        Thread.sleep(5)
        chat.accept(AgentEvent.ToolCallUpdated("tool1", status = ToolStatus.IN_PROGRESS, output = ""))
        assertEquals(started, chat.lastEventAt)

        sessions.checkStalls(started + 60_000, minutes = 1)
        assertTrue(chat.stalled)
    }

}
