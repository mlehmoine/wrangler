package io.github.mlehmoine.wrangler

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.repo.WranglerProject
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.tasks.WranglerState
import java.nio.file.Files

/** Observed mode's poll: hook events become the task's status, and a session that vanished stops counting as live. */
class ObservedSessionsTest : BasePlatformTestCase() {
    private val ctx get() = WranglerProject.getInstance(project).context
    private val observed get() = ctx.observed
    private lateinit var task: TaskRecord
    private var t = 1_000_000L

    override fun setUp() {
        super.setUp()
        val worktree = Files.createTempDirectory("wrangler-observed")
        task = TaskRecord().apply { id = "t_obs_${System.nanoTime()}"; name = "Observed"; worktreePath = worktree.toString(); observed = true }
        TaskService.getInstance(project).importTasks(WranglerState().also { it.tasks += task })
        Files.createDirectories(observed.inbox(task.id))
    }

    override fun tearDown() {
        try { TaskService.getInstance(project).forgetTask(task.id) } finally { super.tearDown() }
    }

    /** As the hook writes it: one file per event; the file's time is the event's. */
    private fun event(json: String) {
        val f = observed.inbox(task.id).resolve("${t / 1000}-${t}.json")
        Files.writeString(f, json)
        Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(t))
        t += 1000
    }

    private fun status() = TaskService.getInstance(project).model.value.agents[task.id]

    fun testHookEventsBecomeTheTasksStatusUntilTheSessionIsGone() {
        event("""{"hook_event_name":"SessionStart","session_id":"abc"}""")
        event("""{"hook_event_name":"UserPromptSubmit","session_id":"abc"}""")
        observed.poll(t)
        assertEquals(SessionState.Working, status()?.state)
        assertTrue(status()!!.observed)
        assertTrue(observed.isLive(task.id))
        assertTrue("read events are removed", Files.list(observed.inbox(task.id)).use { it.toList() }.isEmpty())

        event("""{"hook_event_name":"Stop","session_id":"abc"}""")
        observed.poll(t)
        assertEquals(SessionState.Idle, status()?.state)

        // No Claude Code runs in this worktree: after the second process check without one (every fifth poll), the
        // session has ended.
        repeat(10) { observed.poll(t) }
        assertFalse(observed.isLive(task.id))
        assertEquals("abc", observed.endedSessionId(task.id))
    }

    fun testArchivingStopsShowingTheTerminal() {
        event("""{"hook_event_name":"UserPromptSubmit","session_id":"abc"}""")
        observed.poll(t)
        assertTrue(status()!!.observed)
        TaskService.getInstance(project).setArchived(task.id, true)
        observed.poll(t)
        assertFalse(observed.isLive(task.id))
        assertFalse("the task's own status is shown again", status()?.observed == true)
        // Archived tasks' events are only cleared away.
        event("""{"hook_event_name":"Stop","session_id":"abc"}""")
        observed.poll(t)
        assertTrue(Files.list(observed.inbox(task.id)).use { it.toList() }.isEmpty())
    }
}
