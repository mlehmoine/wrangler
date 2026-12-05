package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.ClaudeSessions
import io.github.mlehmoine.wrangler.agents.ClaudeTranscript
import io.github.mlehmoine.wrangler.agents.EventLog
import io.github.mlehmoine.wrangler.agents.TerminalAgents
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import io.github.mlehmoine.wrangler.ui.chat.TerminalView
import io.github.mlehmoine.wrangler.ui.chat.terminalItems
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalSessionsTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- Read-only view of a terminal session (item 5) ----

    @Test fun transcriptLinesBecomeChatEvents() {
        val lines = listOf(
            """{"type":"user","isSidechain":false,"timestamp":"2026-12-05T10:00:00Z","message":{"role":"user","content":"Fix the cart"}}""",
            """{"type":"user","isMeta":true,"message":{"role":"user","content":"<system stuff>"}}""",
            """{"type":"user","message":{"role":"user","content":"<command-name>/clear</command-name>"}}""",
            """{"type":"assistant","message":{"id":"m1","content":[{"type":"thinking","thinking":"Look at Cart.kt"}]}}""",
            """{"type":"assistant","message":{"id":"m1","content":[{"type":"text","text":"Looking."}]}}""",
            """{"type":"assistant","message":{"id":"m1","content":[{"type":"tool_use","id":"tu1","name":"Edit","input":{"file_path":"/w/Cart.kt","old_string":"a","new_string":"b"}}]}}""",
            """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu1","content":[{"type":"text","text":"ok"}]}]}}""",
            """{"type":"assistant","message":{"id":"m2","content":[{"type":"tool_use","id":"tu2","name":"Bash","input":{"command":"false"}}]}}""",
            """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu2","content":"exit 1","is_error":true}]}}""",
            """{"type":"assistant","message":{"id":"m3","content":[{"type":"tool_use","id":"tu3","name":"TodoWrite","input":{"todos":[{"content":"Fix","status":"in_progress"}]}}]}}""",
            """{"type":"assistant","isSidechain":true,"message":{"id":"m4","content":[{"type":"text","text":"subagent"}]}}""",
            """{"type":"summary","summary":"x"}""",
            "garbage",
        )
        val events = lines.flatMap(ClaudeTranscript::events)
        val user = events.filterIsInstance<AgentEvent.UserMessage>()
        assertEquals(listOf("Fix the cart"), user.map { it.text })
        assertEquals(java.time.Instant.parse("2026-12-05T10:00:00Z").toEpochMilli(), user[0].t)
        assertEquals(1, events.filterIsInstance<AgentEvent.PlanUpdated>().size)

        val state = ChatReducer("term-").applyAll(events)
        val cards = state.items.filterIsInstance<ChatItem.ToolCard>()
        assertEquals(2, cards.size)
        assertEquals("Editing Cart.kt", cards[0].title)
        assertEquals(ToolStatus.COMPLETED, cards[0].status)
        assertEquals("b", cards[0].diffs.single().newText)
        assertEquals(ToolStatus.FAILED, cards[1].status)
        assertEquals("exit 1", cards[1].output)
        assertTrue(state.items.all { it.key.startsWith("term-") })
        assertTrue(state.items.none { it is ChatItem.AssistantMsg && it.markdown.contains("subagent") })
    }

    @Test fun theTerminalViewSaysItsReadOnly() {
        assertEquals(emptyList(), terminalItems(null))
        val live = terminalItems(TerminalView("s", listOf(ChatItem.UserMsg("term-u0", "hi")), live = true))
        assertTrue((live[0] as ChatItem.SystemNote).text.contains("read-only"))
        val ended = terminalItems(TerminalView("s", emptyList(), live = false))
        assertTrue((ended[0] as ChatItem.SystemNote).text.contains("Take Over in Chat"))
    }

    // ---- Other agents, by process (item 6) ----

    @Test fun recognisesAgentProcesses() {
        assertEquals("Gemini CLI", TerminalAgents.agentOf("/opt/homebrew/bin/gemini", emptyList()))
        assertEquals("Codex", TerminalAgents.agentOf("/usr/local/bin/codex", listOf("--full-auto")))
        assertEquals("Gemini CLI", TerminalAgents.agentOf("/usr/bin/node", listOf("--no-warnings", "/u/lib/node_modules/@google/gemini-cli/dist/index.js")))
        assertEquals("Aider", TerminalAgents.agentOf("/usr/bin/python3.12", listOf("/u/.local/bin/aider")))
        assertNull(TerminalAgents.agentOf("/usr/bin/node", listOf("server.js")))
        assertEquals("Claude Code", TerminalAgents.agentOf("/usr/local/bin/claude", emptyList()))
        assertNull(TerminalAgents.agentOf(null, emptyList()))
    }

    @Test fun readsLsofOutput() {
        assertEquals(mapOf(12L to Path.of("/w/a"), 13L to Path.of("/w/b")), TerminalAgents.parseLsof("p12\nfcwd\nn/w/a\np13\nfcwd\nn/w/b\n"))
    }

    @Test fun findsAnAgentRunningInAWorktree() {
        Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        // As given, not resolved: on macOS the temp folder is a link (/var → /private/var), the process reports the real one.
        val worktree = tmp.newFolder("wt").toPath()
        val elsewhere = tmp.newFolder("other").toPath()
        // A stand-in: a node script named gemini, as npm installs Gemini CLI.
        val node = io.github.mlehmoine.wrangler.agents.CommandAgent.resolve("node")
        Assume.assumeTrue("node isn't installed", node != null)
        val script = Files.writeString(tmp.newFolder("bin").toPath().resolve("gemini"), "setTimeout(() => {}, 30000)\n")
        val p = ProcessBuilder(node.toString(), script.toString()).directory(worktree.toFile()).start()
        try {
            val worktrees = mapOf("t1" to worktree, "t2" to elsewhere)
            val deadline = System.currentTimeMillis() + 10_000
            var found: Map<String, List<String>>? = emptyMap()
            while (System.currentTimeMillis() < deadline) {
                found = TerminalAgents.detect(worktrees)
                if (!found.isNullOrEmpty()) break
                Thread.sleep(200)
            }
            assertEquals(mapOf("t1" to listOf("Gemini CLI")), found)
            // A chat's agent (or anything it started) isn't an agent in the terminal.
            assertEquals(emptyMap(), TerminalAgents.detect(worktrees, excluded = setOf(p.pid())))
        } finally {
            p.destroyForcibly()
        }
        assertEquals(emptyMap(), TerminalAgents.detect(emptyMap()))
    }

    @Test fun recognisesClaudeCodeProcesses() {
        assertEquals("Claude Code", TerminalAgents.agentOf("/Users/me/.local/share/claude/versions/2.1.337", emptyList()))
        assertEquals("Claude Code", TerminalAgents.agentOf("/Users/me/.local/share/claude/ClaudeCode.app/Contents/MacOS/claude", listOf("--bg-pty-host")))
        assertEquals("Claude Code", TerminalAgents.agentOf("/usr/bin/node", listOf("/usr/lib/node_modules/@anthropic-ai/claude-code/cli.js")))
    }

    // ---- Continue in terminal / take over (item 7) ----

    @Test fun findsClaudeTranscripts() {
        val config = tmp.newFolder("claude").toPath()
        Files.createDirectories(config.resolve("projects/-w-shop"))
        Files.writeString(config.resolve("projects/-w-shop/0f1e2d3c-aaaa-bbbb-cccc-111122223333.jsonl"), "{}\n")
        val env = mapOf("CLAUDE_CONFIG_DIR" to config.toString())
        assertEquals("-w-shop", ClaudeSessions.transcript("0f1e2d3c-aaaa-bbbb-cccc-111122223333", env)!!.parent.fileName.toString())
        assertNull(ClaudeSessions.transcript("ffffffff-0000-0000-0000-000000000000", env))
        assertNull(ClaudeSessions.transcript("../escape", env))
    }

    @Test fun aSessionCanBeDroppedFromTheLog() {
        val log = EventLog(tmp.newFolder("log").toPath())
        log.append("s1", listOf(AgentEvent.UserMessage("hi")))
        assertEquals(1, log.read("s1").size)
        log.delete("s1")
        assertEquals(emptyList(), log.read("s1"))
    }
}
