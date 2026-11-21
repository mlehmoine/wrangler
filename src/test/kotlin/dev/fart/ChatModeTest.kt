package dev.fart

import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.fart.agents.AgentAdapter
import dev.fart.agents.AgentEvent
import dev.fart.agents.AgentSession
import dev.fart.agents.Availability
import dev.fart.agents.EndReason
import dev.fart.agents.SessionManager
import dev.fart.agents.SessionModes
import dev.fart.agents.SessionSpec
import dev.fart.settings.FartSettings
import dev.fart.tasks.FartState
import dev.fart.tasks.TaskRecord
import dev.fart.tasks.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

/** New and resumed sessions switch to the chat's mode, else the default from Settings; the chat can change it any time. */
class ChatModeTest : BasePlatformTestCase() {
    /** Starts every session in Manual, like the Claude adapter sometimes does, and records mode switches. */
    private class FakeAdapter : AgentAdapter {
        val switches: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var sessions = 0
        override val id = "fake"
        override val displayName = "Fake"
        override fun availability() = Availability.Available
        override suspend fun start(spec: SessionSpec, scope: CoroutineScope): AgentSession = session()
        override suspend fun resume(spec: SessionSpec, sessionId: String, scope: CoroutineScope): AgentSession = session()

        private suspend fun session(): AgentSession {
            val sid = "s${++sessions}"
            // Like a real session, the event stream ends when the session stops.
            val channel = Channel<AgentEvent>(Channel.UNLIMITED)
            channel.send(AgentEvent.SessionStarted(sid, id))
            channel.send(AgentEvent.ModeChanged("default", SessionModes.CLAUDE))
            return object : AgentSession {
                override val sessionId = sid
                override val events = channel.receiveAsFlow()
                override suspend fun sendPrompt(text: String) {}
                override suspend fun answerPermission(requestId: String, optionId: String?) {}
                override suspend fun setMode(modeId: String) { switches += modeId; channel.send(AgentEvent.ModeChanged(modeId)) }
                override suspend fun interrupt() {}
                override suspend fun stop() {
                    if (channel.isClosedForSend) return
                    channel.send(AgentEvent.SessionEnded(EndReason.STOPPED)); channel.close()
                }
            }
        }
    }

    private val fake = FakeAdapter()
    private lateinit var task: TaskRecord
    private val sessions get() = SessionManager.getInstance(project)

    override fun setUp() {
        super.setUp()
        ExtensionTestUtil.maskExtensions(AgentAdapter.EP_NAME, listOf(fake), testRootDisposable)
        task = TaskRecord().apply { id = "t_mode_${System.nanoTime()}"; name = "Mode"; worktreePath = myFixture.tempDirPath; agentId = "fake" }
        TaskService.getInstance(project).importLegacy(FartState().also { it.tasks += task })
    }

    override fun tearDown() {
        try {
            runBlocking { withTimeout(10_000) { sessions.stopNow(task.id) } }
            FartSettings.getInstance().state.defaultModeId = SessionModes.AUTO
        } finally {
            super.tearDown()
        }
    }

    private fun startAndWait() = runBlocking { withTimeout(10_000) { sessions.start(task.id).join() } }
    /** Events reach the chat on a background collector: wait (briefly) for the mode to settle on [expected]. */
    private fun currentMode(expected: String? = null): String? = runBlocking {
        withTimeoutOrNull(5_000) { sessions.chat(task.id).state.first { expected == null || it.currentMode == expected } }
        sessions.chat(task.id).state.value.currentMode
    }

    fun testNewSessionSwitchesToDefaultMode() {
        startAndWait()
        assertEquals(listOf("auto"), fake.switches)
        assertEquals("auto", currentMode("auto"))
    }

    fun testAgentsDefaultLeavesTheModeAlone() {
        FartSettings.getInstance().state.defaultModeId = ""
        startAndWait()
        runBlocking { withTimeout(10_000) { sessions.chat(task.id).modesReportedBy.first { it != null } } }
        assertEquals(emptyList<String>(), fake.switches)
        assertEquals("default", currentMode("default"))
    }

    fun testChatChoiceWinsAndIsReappliedOnTheNextSession() {
        runBlocking { sessions.setMode(task.id, "plan").join() }        // before any session: just remembered
        assertEquals("plan", TaskService.getInstance(project).model.value.task(task.id)?.modeId)
        assertEquals("plan", sessions.preferredMode(task.id))
        startAndWait()
        assertEquals(listOf("plan"), fake.switches)

        runBlocking { sessions.setMode(task.id, "acceptEdits").join() } // while running: applied now
        assertEquals(listOf("plan", "acceptEdits"), fake.switches)

        runBlocking { sessions.newSession(task.id).join() }              // new session starts in Manual again
        assertEquals(listOf("plan", "acceptEdits", "acceptEdits"), fake.switches)
        assertEquals("acceptEdits", currentMode("acceptEdits"))
    }

    fun testSettingsPageBuildsAndSaves() {
        val page = dev.fart.settings.FartConfigurable()
        try {
            assertNotNull(page.createComponent())
            page.reset()
            assertFalse(page.isModified)
            assertEquals("auto", FartSettings.getInstance().defaultModeId)
        } finally {
            page.disposeUIResources()
        }
    }
}
