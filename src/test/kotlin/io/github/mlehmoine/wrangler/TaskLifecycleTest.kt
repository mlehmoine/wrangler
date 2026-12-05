package io.github.mlehmoine.wrangler

import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.AgentAdapter
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.AgentSession
import io.github.mlehmoine.wrangler.agents.Availability
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.agents.SessionSpec
import io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.tasks.WranglerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The task service's rules under concurrent use, and Take Over in Chat's handling of the chat's history. */
class TaskLifecycleTest : BasePlatformTestCase() {
    /** Stands in for Claude Code: Take Over always resumes with the Claude Code adapter. */
    private class FakeClaude : AgentAdapter {
        @Volatile var resumeFails = false
        override val id = ClaudeCodeAdapter.ID
        override val displayName = "Claude Code"
        override fun availability() = Availability.Available
        override suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession = session("s-new")
        override suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession {
            if (resumeFails) error("session is in use")
            return session(sessionId)
        }

        private suspend fun session(sid: String): AgentSession {
            val channel = Channel<AgentEvent>(Channel.UNLIMITED)
            channel.send(AgentEvent.SessionStarted(sid, id))
            channel.send(AgentEvent.UserMessage("hello from $sid"))
            return object : AgentSession {
                override val sessionId = sid
                override val events = channel.receiveAsFlow()
                override suspend fun sendPrompt(text: String) {}
                override suspend fun answerPermission(requestId: String, optionId: String?) {}
                override suspend fun setMode(modeId: String) {}
                override suspend fun interrupt() {}
                override suspend fun stop() {
                    if (channel.isClosedForSend) return
                    channel.send(AgentEvent.SessionEnded(EndReason.STOPPED)); channel.close()
                }
            }
        }
    }

    private val fake = FakeClaude()
    private val service get() = TaskService.getInstance(project)
    private val sessions get() = SessionManager.getInstance(project)
    private val added = mutableListOf<String>()

    override fun setUp() {
        super.setUp()
        ExtensionTestUtil.maskExtensions(AgentAdapter.EP_NAME, listOf(fake), testRootDisposable)
    }

    override fun tearDown() {
        try {
            runBlocking { withTimeout(10_000) { added.forEach { sessions.stopNow(it) } } }
            added.forEach { service.forgetTask(it) }
        } finally {
            super.tearDown()
        }
    }

    private fun add(configure: TaskRecord.() -> Unit): TaskRecord {
        val t = TaskRecord().apply { id = "t_life_${System.nanoTime()}"; name = "Life"; worktreePath = myFixture.tempDirPath; configure() }
        service.importTasks(WranglerState().also { it.tasks += t })
        added += t.id
        return t
    }

    fun testOnlyOneMainCheckoutTaskCanBeUnarchived() {
        val a = add { mainCheckout = true; archived = true; worktreePath = "/repo-main" }
        val b = add { mainCheckout = true; archived = true; worktreePath = "/repo-main" }
        service.setArchived(a.id, false)
        assertThrows(IllegalStateException::class.java) { service.setArchived(b.id, false) }
        assertTrue(service.model.value.task(b.id)!!.archived)
    }

    fun testSetupIsClaimedOnce() {
        val t = add { setup = SetupState.NONE }
        assertTrue(service.claimSetup(t.id))
        assertFalse("a second setup must not start while one runs", service.claimSetup(t.id))
        assertEquals(SetupState.RUNNING, service.model.value.task(t.id)!!.setup)
    }

    /** Updates from many threads at once: what the UI sees in the end is the last state, not an older snapshot. */
    fun testConcurrentUpdatesEndInTheLatestState() {
        val t = add {}
        val pool = Executors.newFixedThreadPool(8)
        val done = CountDownLatch(400)
        repeat(400) { i -> pool.execute { service.updateTask(t.id, touch = false) { info["n$i"] = "x" }; done.countDown() } }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(400, service.model.value.task(t.id)!!.info.size)
    }

    /** A take-over that can't resume keeps what the chat had of the session, and starts nothing in its place. */
    fun testAFailedTakeOverKeepsTheChatsHistory() = runBlocking {
        val t = add { agentId = ClaudeCodeAdapter.ID; sessionIds = mutableListOf() }
        withTimeout(10_000) { sessions.start(t.id).join() }
        val before = withTimeout(10_000) { waitFor { sessions.chat(t.id).state.value.items.isNotEmpty() } }
        withTimeout(10_000) { sessions.stopNow(t.id) }
        assertEquals(listOf("s-new"), service.model.value.task(t.id)!!.sessionIds)

        fake.resumeFails = true
        withTimeout(10_000) { sessions.takeOver(t.id, "s-new").join() }
        assertEquals(listOf("s-new"), service.model.value.task(t.id)!!.sessionIds)
        val after = sessions.chat(t.id).state.value.items
        assertTrue("the earlier messages are still shown", after.containsAll(before))
        assertFalse("nothing was started instead", sessions.status(t.id).running)
    }

    /** A take-over that works replaces the chat's partial copy of the session with the agent's replay of all of it. */
    fun testATakeOverReplacesThePartialCopy() = runBlocking {
        val t = add { agentId = ClaudeCodeAdapter.ID; sessionIds = mutableListOf() }
        withTimeout(10_000) { sessions.start(t.id).join() }
        withTimeout(10_000) { waitFor { sessions.chat(t.id).state.value.items.isNotEmpty() } }
        withTimeout(10_000) { sessions.stopNow(t.id) }

        withTimeout(10_000) { sessions.takeOver(t.id, "s-new").join() }
        val items = withTimeout(10_000) { waitFor { sessions.chat(t.id).state.value.items.any { it is io.github.mlehmoine.wrangler.ui.chat.ChatItem.UserMsg } } }
        assertEquals(listOf("s-new"), service.model.value.task(t.id)!!.sessionIds)
        assertEquals("the replay, once", 1, items.count { it is io.github.mlehmoine.wrangler.ui.chat.ChatItem.UserMsg })
    }

    /** While a task is being removed, nothing starts in it; once removed, its agent is stopped and its chat dropped. */
    fun testNoAgentStartsWhileTheTaskIsRemoved() = runBlocking {
        val t = add { agentId = ClaudeCodeAdapter.ID; sessionIds = mutableListOf() }
        assertTrue(service.beginRemoval(t.id))
        assertFalse("one removal at a time", service.beginRemoval(t.id))
        withTimeout(10_000) { sessions.send(t.id, "do it").join() }
        assertFalse(sessions.status(t.id).running)
        assertTrue(service.model.value.task(t.id)!!.sessionIds.isEmpty())
        assertFalse("no setup in a worktree being removed", service.claimSetup(t.id))
        service.endRemoval(t.id)

        withTimeout(10_000) { sessions.start(t.id).join() }
        assertTrue(sessions.status(t.id).running)
        withTimeout(10_000) { sessions.forget(t.id) }
        assertEquals(io.github.mlehmoine.wrangler.agents.SessionState.NotStarted, sessions.status(t.id))
    }

    /** Removing a task deletes the directories named by its id: only an id that can't name anything else. */
    fun testOnlyPlainTaskIdsNameDirectories() {
        assertTrue(SessionManager.isOwnDirName("t_1a2b3c"))
        for (bad in listOf("", ".", "..", "../x", "a/b", "sessions", "t 1")) assertFalse(bad, SessionManager.isOwnDirName(bad))
    }

    private suspend fun waitFor(ok: () -> Boolean): List<io.github.mlehmoine.wrangler.ui.chat.ChatItem> {
        while (!ok()) kotlinx.coroutines.delay(20)
        return sessions.chat(added.last()).state.value.items
    }
}
