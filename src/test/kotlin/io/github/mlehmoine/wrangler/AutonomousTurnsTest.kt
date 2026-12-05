package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.agents.acp.AutonomousTurns
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Output the agent sends outside a prompt is a turn of its own. */
class AutonomousTurnsTest {
    private val out = mutableListOf<AgentEvent>()
    private val turns = AutonomousTurns { out += it }

    private val chunk = AgentEvent.AssistantDelta("m", "done")
    private val usage = AgentEvent.Usage(10, 100)
    private fun names() = out.map {
        when (it) {
            is AgentEvent.TurnStarted -> if (it.autonomous) "start(auto)" else "start"
            is AgentEvent.TurnEnded -> "end"
            is AgentEvent.AssistantDelta -> "chunk"
            is AgentEvent.Usage -> "usage"
            is AgentEvent.ToolCallStarted, is AgentEvent.ToolCallUpdated -> "tool"
            is AgentEvent.TitleChanged -> "title"
            else -> it::class.simpleName!!
        }
    }

    @Test fun aPromptsOutputIsItsOwnTurns() {
        turns.promptStarted()
        turns.update("agent_message_chunk", listOf(chunk), endsTurn = false)
        turns.update("usage_update", listOf(usage), endsTurn = true)
        turns.promptEnded(AgentEvent.TurnEnded("end_turn"))
        assertEquals(listOf("chunk", "usage", "end"), names())
    }

    @Test fun outputOutsideAPromptOpensATurnItsCostReportCloses() {
        assertTrue(turns.update("agent_message_chunk", listOf(chunk), endsTurn = false))
        assertTrue(turns.update("usage_update", listOf(usage), endsTurn = false))
        assertFalse(turns.update("usage_update", listOf(usage), endsTurn = true))
        assertEquals(listOf("start(auto)", "chunk", "usage", "usage", "end"), names())
    }

    @Test fun usageAndTitlesAloneDontOpenOne() {
        turns.update("usage_update", listOf(usage), endsTurn = true)
        turns.update("session_info_update", listOf(AgentEvent.TitleChanged("t")), endsTurn = false)
        assertEquals(listOf("usage", "title"), names())
    }

    @Test fun aPermissionRequestOpensOne() {
        turns.permission(AgentEvent.PermissionResolved("p", null))
        assertEquals("start(auto)", names().first())
    }

    @Test fun quietClosesItOnlyOnceNoToolCallIsRunning() {
        turns.update("tool_call", listOf(AgentEvent.ToolCallStarted("t", "execute", "make", ToolStatus.IN_PROGRESS)), endsTurn = false)
        assertFalse(turns.quiet(), "a running build isn't quiet")
        turns.update("tool_call_update", listOf(AgentEvent.ToolCallUpdated("t", status = ToolStatus.COMPLETED)), endsTurn = false)
        assertTrue(turns.quiet())
        assertEquals(listOf("start(auto)", "tool", "tool", "end"), names())
        assertTrue(turns.quiet(), "nothing left to watch")
        assertEquals(1, out.count { it is AgentEvent.TurnEnded })
    }

    @Test fun aPromptTakesAnOpenTurnOver() {
        turns.update("agent_message_chunk", listOf(chunk), endsTurn = false)
        turns.promptStarted()
        turns.update("agent_message_chunk", listOf(chunk), endsTurn = false)
        turns.promptEnded(AgentEvent.TurnEnded("end_turn"))
        assertTrue(turns.quiet())
        assertEquals(listOf("start(auto)", "chunk", "chunk", "end"), names())
    }
}
