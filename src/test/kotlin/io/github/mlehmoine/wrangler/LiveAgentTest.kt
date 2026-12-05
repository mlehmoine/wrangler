package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Talks to the real Claude Code ACP adapter. Skipped unless run with `-Dwrangler.liveAgent=true`
 * (uses your Claude login and a few tokens): ./gradlew test --tests io.github.mlehmoine.wrangler.LiveAgentTest -Dwrangler.liveAgent=true
 */
class LiveAgentTest {
    /** Your own ~/.jetbrains/acp.json Claude entry (e.g. the Subscription ACP Agent plugin's), launched as configured. */
    @Test fun acpJsonAgentRoundTrip() = runBlocking {
        assumeTrue(System.getProperty("wrangler.liveAgent") == "true")
        val agent = io.github.mlehmoine.wrangler.agents.AcpJsonAgents.load().firstOrNull { "claude" in it.command.args.joinToString(" ") }
        assumeTrue("no Claude entry in ~/.jetbrains/acp.json", agent != null)
        val dir = Files.createTempDirectory("wrangler-live")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = withTimeout(180_000) { agent!!.start(io.github.mlehmoine.wrangler.agents.SessionSpec(dir), scope) }
            val events = mutableListOf<AgentEvent>()
            scope.launch { session.events.collect { synchronized(events) { events += it } } }
            withTimeout(120_000) { session.sendPrompt("Reply with exactly the word: pong") }
            session.stop()
            val all = synchronized(events) { events.toList() }
            assertTrue("pong" in all.filterIsInstance<AgentEvent.AssistantDelta>().joinToString("") { it.text }.lowercase())
            assertTrue(all.filterIsInstance<AgentEvent.SessionStarted>().single().agentId == agent!!.id)
            val account = all.filterIsInstance<AgentEvent.Account>().lastOrNull()
            println("acp.json agent '${agent.name}' account: ${account?.label} kind=${account?.kind} subscription=${account?.subscription}")
            assertTrue(account?.subscription == true, "expected a subscription login, got $account")
        } finally {
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun realAdapterRoundTrip() = runBlocking {
        assumeTrue(System.getProperty("wrangler.liveAgent") == "true")
        val npx = ClaudeCodeAdapter.npx() ?: error("npx not found")
        val dir = Files.createTempDirectory("wrangler-live")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = withTimeout(120_000) {
                AcpSession.launch(AcpCommand(npx.toString(), listOf("-y", ClaudeCodeAdapter.PACKAGE)), dir, System.getenv(), scope, null, agentId = ClaudeCodeAdapter.ID)
            }
            val events = mutableListOf<AgentEvent>()
            scope.launch { session.events.collect { synchronized(events) { events += it } } }
            withTimeout(120_000) { session.sendPrompt("Reply with exactly the word: pong") }
            session.stop()
            val text = synchronized(events) { events.filterIsInstance<AgentEvent.AssistantDelta>().joinToString("") { it.text } }
            assertTrue("pong" in text.lowercase(), text)
            assertTrue(synchronized(events) { events.any { it is AgentEvent.SessionEnded } })
        } finally {
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Claude in Chrome reaches an ACP session only when Wrangler asks for it: under the SDK, Claude Code ignores its
     * "Enabled by default" setting. Needs the Chrome extension installed and paired.
     */
    @Test fun realAdapterGetsClaudeInChrome() = runBlocking {
        assumeTrue(System.getProperty("wrangler.liveAgent") == "true")
        suspend fun hasChromeTools(env: Map<String, String>): String {
            val npx = ClaudeCodeAdapter.npx() ?: error("npx not found")
            val dir = Files.createTempDirectory("wrangler-live")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val session = withTimeout(120_000) {
                    AcpSession.launch(AcpCommand(npx.toString(), listOf("-y", ClaudeCodeAdapter.PACKAGE)), dir,
                        System.getenv() + env, scope, null, agentId = ClaudeCodeAdapter.ID)
                }
                val events = mutableListOf<AgentEvent>()
                scope.launch { session.events.collect { synchronized(events) { events += it } } }
                withTimeout(120_000) {
                    session.sendPrompt("Without calling any tool: is any tool available to you, loaded or deferred, whose name " +
                        "starts with mcp__claude-in-chrome__? Reply with exactly YES or NO.")
                }
                session.stop()
                return synchronized(events) { events.filterIsInstance<AgentEvent.AssistantDelta>().joinToString("") { it.text } }.trim()
            } finally {
                scope.cancel()
                dir.toFile().deleteRecursively()
            }
        }
        val on = hasChromeTools(ClaudeCodeAdapter.chromeEnv(true))
        val off = hasChromeTools(ClaudeCodeAdapter.chromeEnv(false))
        println("Claude in Chrome on: $on / off: $off")
        assertTrue("YES" in on.uppercase(), on)
        assertTrue("NO" in off.uppercase(), off)
    }

    /** Lists the models and effort levels and switches them (session/set_config_option); no prompt is sent. */
    @Test fun realAdapterSwitchesModel() = runBlocking {
        assumeTrue(System.getProperty("wrangler.liveAgent") == "true")
        val npx = ClaudeCodeAdapter.npx() ?: error("npx not found")
        val dir = Files.createTempDirectory("wrangler-live")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = withTimeout(120_000) {
                AcpSession.launch(AcpCommand(npx.toString(), listOf("-y", ClaudeCodeAdapter.PACKAGE)), dir, System.getenv(), scope, null, agentId = ClaudeCodeAdapter.ID)
            }
            val events = mutableListOf<AgentEvent>()
            scope.launch { session.events.collect { synchronized(events) { events += it } } }
            val offered = withTimeout(30_000) {
                while (synchronized(events) { events.none { it is AgentEvent.ModelChanged && !it.available.isNullOrEmpty() } }) kotlinx.coroutines.delay(50)
                synchronized(events) { events.filterIsInstance<AgentEvent.ModelChanged>().first { !it.available.isNullOrEmpty() } }
            }
            println("models: current=${offered.currentModelId} offered=${offered.available!!.map { "${it.id}=${it.label}" }}")
            val effort = synchronized(events) { events.filterIsInstance<AgentEvent.EffortChanged>().last() }
            println("effort: current=${effort.currentEffortId} offered=${effort.available?.map { it.id }}")
            withTimeout(30_000) { session.setEffort("high") }
            kotlinx.coroutines.delay(500)   // events reach the list on the collector coroutine
            println("effort events: " + synchronized(events) { events.filterIsInstance<AgentEvent.EffortChanged>().map { it.currentEffortId } })
            assertEquals("high", synchronized(events) { events.filterIsInstance<AgentEvent.EffortChanged>().last().currentEffortId })
            // Not "opus": the adapter reports that as "default" while Default is Opus.
            val target = offered.available!!.map { it.id }.firstOrNull { it == "haiku" } ?: offered.available!!.last().id
            withTimeout(30_000) { session.setModel(target) }
            kotlinx.coroutines.delay(500)
            println("model events: " + synchronized(events) { events.filterIsInstance<AgentEvent.ModelChanged>().map { it.currentModelId } })
            println("effort after switching to $target: " + synchronized(events) {
                events.filterIsInstance<AgentEvent.EffortChanged>().last().let { "${it.currentEffortId} ${it.available?.map { a -> a.id }}" }
            })
            val last = synchronized(events) { events.filterIsInstance<AgentEvent.ModelChanged>().last() }
            assertEquals(target, last.currentModelId)
            session.stop()
        } finally {
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }
}
