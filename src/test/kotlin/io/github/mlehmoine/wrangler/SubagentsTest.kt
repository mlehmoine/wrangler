package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.AgentStatus
import io.github.mlehmoine.wrangler.agents.ObservedState
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.agents.SubagentActivity
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.agents.acp.AcpUpdates
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.ui.DetailLine
import io.github.mlehmoine.wrangler.ui.TaskDetails
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import io.github.mlehmoine.wrangler.ui.chat.Subagents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Claude Code's sub-agents, from a recording of the real adapter (claude-agent-acp 0.107.0): the main agent starts one
 * sub-agent ("Count files"), which runs `ls` and hands its report back.
 */
class SubagentsTest {
    private val updates: List<JsonObject> = javaClass.getResource("/acp/04-subagent-updates.jsonl")!!.readText().lines()
        .filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject["params"]!!.jsonObject["update"]!!.jsonObject }
    private val events = updates.flatMap(AcpUpdates::map)

    private val agentCall get() = events.filterIsInstance<AgentEvent.ToolCallStarted>().single { it.subagent }

    @Test fun theAgentCallAndItsSubAgentsCallsAreTold() {
        val started = events.filterIsInstance<AgentEvent.ToolCallStarted>()
        assertEquals(3, started.size)
        assertEquals(null, agentCall.parentId)
        // The sub-agent's own calls name the Agent call they belong to.
        assertEquals(listOf(agentCall.id, agentCall.id), started.filter { !it.subagent }.map { it.parentId })
        assertEquals("ls /work", started[1].title)
    }

    @Test fun aSubAgentsMessagesAreNotTheAgentsReply() {
        val chunk = """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"working on it"},
            "_meta":{"claudeCode":{"parentToolUseId":"toolu_1"}}}"""
        assertEquals(emptyList(), AcpUpdates.map(Json.parseToJsonElement(chunk).jsonObject))
        val own = """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"done"}}"""
        assertEquals(1, AcpUpdates.map(Json.parseToJsonElement(own).jsonObject).size)
    }

    @Test fun theChatShowsTheSubAgentsCallsInsideItsCard() {
        val chat = ChatReducer().applyAll(events)
        val nested = Subagents.nest(chat.items)
        val top = nested.items.filterIsInstance<ChatItem.ToolCard>()
        assertEquals(listOf("Count files"), top.map { it.title })
        assertTrue(top.single().subagent)
        assertEquals(listOf("ls /work", "SubagentHandback"), nested.children.getValue(agentCall.id).map { it.title })
        assertEquals("The subagent found 1 file in the current directory: `a.txt`.",
            nested.items.filterIsInstance<ChatItem.AssistantMsg>().single().markdown)
    }

    @Test fun aSubAgentIsRunningUntilItsCardFinishes() {
        val reducer = ChatReducer()
        var whileListing: List<SubagentActivity>? = null
        for (e in events) {
            val state = reducer.apply(e)
            if (e is AgentEvent.ToolCallStarted && e.title == "ls /work") whileListing = Subagents.running(state.items)
        }
        assertEquals(listOf(SubagentActivity("Count files", "ls /work")), whileListing)
        assertEquals(emptyList(), Subagents.running(reducer.snapshot().items))
    }

    /** Started in the background, its Agent call returns at once: it's running while any of its calls is. */
    @Test fun aBackgroundSubAgentIsRunningWhileItsCallsAre() {
        val items = ChatReducer().applyAll(listOf(
            AgentEvent.ToolCallStarted("a", "think", "Review", ToolStatus.COMPLETED, subagent = true),
            AgentEvent.ToolCallStarted("b", "execute", "git diff", ToolStatus.IN_PROGRESS, parentId = "a"),
        )).items
        assertEquals(listOf(SubagentActivity("Review", "git diff")), Subagents.running(items))
    }

    /** Issue #20: the Agent call's "Async agent launched" result is metadata for the model, not for the card. */
    @Test fun aBackgroundSubAgentsLaunchNoticeIsNotShown() {
        val notice = "Async agent launched successfully. (This tool result is internal metadata — never quote or paste any " +
            "part of it, including the agentId below, into a user-facing message.)\nagentId: a1b2c3"
        val items = ChatReducer().applyAll(listOf(
            AgentEvent.ToolCallStarted("a", "think", "Review", ToolStatus.IN_PROGRESS, subagent = true),
            AgentEvent.ToolCallUpdated("a", status = ToolStatus.COMPLETED, output = notice),
            AgentEvent.ToolCallUpdated("x", status = ToolStatus.COMPLETED, output = notice, subagent = true),
        )).items.filterIsInstance<ChatItem.ToolCard>()
        assertEquals(listOf("Running in the background.", "Running in the background."), items.map { it.output })
        // Any other call's output, and a sub-agent's report, is shown as it is.
        assertEquals(notice, Subagents.shownOutput(false, notice))
        assertEquals("Found 3 files.", Subagents.shownOutput(true, "Found 3 files."))
    }

    /** Its card agrees: running (no ✓, no duration) until its last call finishes, then timed to that call's end. */
    @Test fun aBackgroundSubAgentsCardRunsUntilItsCallsFinish() {
        val reducer = ChatReducer()
        fun card() = Subagents.nest(reducer.snapshot().items).items.filterIsInstance<ChatItem.ToolCard>().single()
        reducer.applyAll(listOf(
            AgentEvent.ToolCallStarted("a", "think", "Review", ToolStatus.IN_PROGRESS, subagent = true, t = 1_000),
            AgentEvent.ToolCallStarted("b", "execute", "git diff", ToolStatus.IN_PROGRESS, parentId = "a", t = 2_000),
            AgentEvent.ToolCallUpdated("a", status = ToolStatus.COMPLETED, t = 4_000),
        ))
        assertEquals(ToolStatus.IN_PROGRESS, card().status)
        assertEquals(null, card().durationMs)
        reducer.apply(AgentEvent.ToolCallUpdated("b", status = ToolStatus.COMPLETED, t = 30_000))
        assertEquals(ToolStatus.COMPLETED, card().status)
        assertEquals(29_000, card().durationMs)
    }

    /** A sub-agent's own sub-agent keeps both cards running. */
    @Test fun aNestedBackgroundSubAgentKeepsItsAncestorsRunning() {
        val nested = Subagents.nest(ChatReducer().applyAll(listOf(
            AgentEvent.ToolCallStarted("a", "think", "Outer", ToolStatus.IN_PROGRESS, subagent = true, t = 1),
            AgentEvent.ToolCallStarted("b", "think", "Inner", ToolStatus.IN_PROGRESS, parentId = "a", subagent = true, t = 2),
            AgentEvent.ToolCallUpdated("b", status = ToolStatus.COMPLETED, t = 3),
            AgentEvent.ToolCallUpdated("a", status = ToolStatus.COMPLETED, t = 4),
            AgentEvent.ToolCallStarted("c", "read", "Read x", ToolStatus.IN_PROGRESS, parentId = "b", t = 5),
        )).items)
        assertEquals(ToolStatus.IN_PROGRESS, nested.items.filterIsInstance<ChatItem.ToolCard>().single().status)
        assertEquals(ToolStatus.IN_PROGRESS, nested.children.getValue("a").single().status)
    }

    @Test fun theTaskListShowsItsSubAgents() {
        val task = TaskRecord().apply { id = "t"; name = "t"; sessionIds += "s" }
        fun lines(n: Int) = TaskDetails.lines(task, WranglerModel(tasks = listOf(task), agents = mapOf("t" to AgentStatus(
            SessionState.Working, activity = "Waiting for its sub-agent: Count files",
            subagents = (1..n).map { SubagentActivity("Agent $it", if (it == 1) "ls /work" else null) },
        )))).filter { it.kind == DetailLine.Kind.SUBAGENT }.map { it.text }
        assertEquals(listOf("Sub-agent: Agent 1 · ls /work", "Sub-agent: Agent 2"), lines(2))
        assertEquals(listOf("Sub-agent: Agent 1 · ls /work", "Sub-agent: Agent 2", "Sub-agent: Agent 3", "… and 2 more sub-agents"), lines(5))
        assertEquals(emptyList(), lines(0))
    }

    /** In the terminal, the hooks bracket each sub-agent: its Agent call's PreToolUse and PostToolUse. */
    @Test fun terminalSubAgentsComeFromTheHooks() {
        fun pre(id: String, description: String) =
            """{"hook_event_name":"PreToolUse","tool_name":"Agent","tool_use_id":"$id","tool_input":{"description":"$description","prompt":"…"}}"""
        var s = ObservedState().add("""{"hook_event_name":"UserPromptSubmit"}""", 1)
        s = s.add(pre("a", "Count files"), 2).add(pre("b", "Read docs"), 3)
        assertEquals(listOf("Count files", "Read docs"), s.toStatus(null, false).subagents.map { it.title })
        s = s.add("""{"hook_event_name":"PostToolUse","tool_name":"Agent","tool_use_id":"a"}""", 4)
        assertEquals(listOf("Read docs"), s.subagents.values.toList())
        // The turn is over: none is left waiting.
        assertEquals(emptyMap(), s.add("""{"hook_event_name":"Stop"}""", 5).subagents)
    }
}
