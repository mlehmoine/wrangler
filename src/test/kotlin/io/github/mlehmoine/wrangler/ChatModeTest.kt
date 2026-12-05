package io.github.mlehmoine.wrangler

import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.AgentAdapter
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.AgentSession
import io.github.mlehmoine.wrangler.agents.Availability
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.agents.SessionModes
import io.github.mlehmoine.wrangler.agents.SessionSpec
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import io.github.mlehmoine.wrangler.tasks.WranglerState
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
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
        val modelSwitches: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val effortSwitches: MutableList<String> = Collections.synchronizedList(mutableListOf())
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
            channel.send(AgentEvent.ModelChanged("default", MODELS))
            channel.send(AgentEvent.EffortChanged("default", EFFORTS))
            return object : AgentSession {
                override val sessionId = sid
                override val events = channel.receiveAsFlow()
                override suspend fun sendPrompt(text: String) {}
                override suspend fun answerPermission(requestId: String, optionId: String?) {}
                override suspend fun setMode(modeId: String) { switches += modeId; channel.send(AgentEvent.ModeChanged(modeId)) }
                override suspend fun setModel(modelId: String) {
                    modelSwitches += modelId
                    channel.send(AgentEvent.ModelChanged(modelId))
                    // Stricter than the Claude adapter (which keeps the level across switches): here Haiku has no
                    // effort levels and other models reset to their default, so re-applying the chat's level is covered.
                    channel.send(if (modelId == "haiku") AgentEvent.EffortChanged(null, emptyList()) else AgentEvent.EffortChanged("default", EFFORTS))
                }
                override suspend fun setEffort(effortId: String) { effortSwitches += effortId; channel.send(AgentEvent.EffortChanged(effortId)) }
                override suspend fun interrupt() {}
                override suspend fun stop() {
                    if (channel.isClosedForSend) return
                    channel.send(AgentEvent.SessionEnded(EndReason.STOPPED)); channel.close()
                }
            }
        }
    }

    private val fake = FakeAdapter()

    companion object {
        val MODELS = listOf(
            io.github.mlehmoine.wrangler.agents.SessionModel("default", "Default (recommended)", "Opus 5.5"),
            io.github.mlehmoine.wrangler.agents.SessionModel("sonnet", "Sonnet 5.5", "Most efficient for simpler tasks"),
            io.github.mlehmoine.wrangler.agents.SessionModel("haiku", "Haiku 5.5", "Fastest for quick answers"),
        )
        val EFFORTS = listOf("default", "low", "medium", "high", "max").map { io.github.mlehmoine.wrangler.agents.SessionModel(it, it.replaceFirstChar(Char::uppercase)) }
    }
    private lateinit var task: TaskRecord
    private val sessions get() = SessionManager.getInstance(project)

    override fun setUp() {
        super.setUp()
        ExtensionTestUtil.maskExtensions(AgentAdapter.EP_NAME, listOf(fake), testRootDisposable)
        task = TaskRecord().apply { id = "t_mode_${System.nanoTime()}"; name = "Mode"; worktreePath = myFixture.tempDirPath; agentId = "fake" }
        TaskService.getInstance(project).importTasks(WranglerState().also { it.tasks += task })
    }

    override fun tearDown() {
        try {
            runBlocking { withTimeout(10_000) { sessions.stopNow(task.id) } }
            WranglerSettings.getInstance().state.defaultModeId = SessionModes.AUTO
            WranglerSettings.getInstance().state.agents.removeIf { it.id == "fake" }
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
        WranglerSettings.getInstance().state.defaultModeId = ""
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
        val page = io.github.mlehmoine.wrangler.settings.WranglerConfigurable()
        try {
            assertNotNull(page.createComponent())
            page.reset()
            assertFalse(page.isModified)
            assertEquals("auto", WranglerSettings.getInstance().defaultModeId)
        } finally {
            page.disposeUIResources()
        }
    }

    private fun currentModel(expected: String): String? = runBlocking {
        withTimeoutOrNull(5_000) { sessions.chat(task.id).state.first { it.currentModel == expected } }
        sessions.chat(task.id).state.value.currentModel
    }

    fun testModelIsShownAndKeptAcrossSessions() {
        startAndWait()
        assertEquals("default", currentModel("default"))     // agent's default: no switch
        assertEquals(emptyList<String>(), fake.modelSwitches)
        assertEquals("Default (Opus 5.5)", sessions.chat(task.id).state.value.models.first().label)
        assertEquals(MODELS, WranglerSettings.getInstance().knownModels("fake"))   // remembered for chats that haven't started
        assertEquals(emptyList<io.github.mlehmoine.wrangler.agents.SessionModel>(), WranglerSettings.getInstance().knownModels("other-agent"))

        runBlocking { sessions.setModel(task.id, "sonnet").join() }     // while running: applied now
        assertEquals("sonnet", currentModel("sonnet"))
        runBlocking { sessions.newSession(task.id).join() }             // next session starts on the default again
        assertEquals(listOf("sonnet", "sonnet"), fake.modelSwitches)
        assertEquals("sonnet", currentModel("sonnet"))
    }

    fun testModelChosenBeforeStartIsApplied() {
        runBlocking { sessions.setModel(task.id, "haiku").join() }
        startAndWait()
        assertEquals(listOf("haiku"), fake.modelSwitches)
        assertEquals("haiku", currentModel("haiku"))
    }

    private fun currentEffort(expected: String?): String? = runBlocking {
        withTimeoutOrNull(5_000) { sessions.chat(task.id).state.first { it.currentEffort == expected } }
        sessions.chat(task.id).state.value.currentEffort
    }

    fun testEffortIsKeptAcrossSessionsAndModelSwitches() {
        runBlocking { sessions.setEffort(task.id, "high").join() }      // before start: remembered
        startAndWait()
        assertEquals(listOf("high"), fake.effortSwitches)
        assertEquals("high", currentEffort("high"))

        runBlocking { sessions.setModel(task.id, "sonnet").join() }     // model switch resets effort: re-applied
        assertEquals(listOf("high", "high"), fake.effortSwitches)
        assertEquals("high", currentEffort("high"))

        runBlocking { sessions.setModel(task.id, "haiku").join() }      // a model without effort levels
        assertEquals(null, currentEffort(null))
        assertEquals(emptyList<io.github.mlehmoine.wrangler.agents.SessionModel>(), sessions.availableEfforts(task.id, sessions.chat(task.id).state.value))
        assertEquals(listOf("high", "high"), fake.effortSwitches)

        runBlocking { sessions.setModel(task.id, "sonnet").join() }     // back to one with levels: re-applied
        assertEquals(listOf("high", "high", "high"), fake.effortSwitches)
        assertEquals(EFFORTS, WranglerSettings.getInstance().knownEfforts("fake"))   // empty lists aren't remembered
    }

    fun testModelAndEffortChosenBeforeStartAreAppliedInOrder() {
        runBlocking { sessions.setModel(task.id, "sonnet").join(); sessions.setEffort(task.id, "max").join() }
        startAndWait()
        assertEquals(listOf("sonnet"), fake.modelSwitches)
        assertEquals(listOf("max"), fake.effortSwitches)
        assertEquals("max", currentEffort("max"))
    }
}
