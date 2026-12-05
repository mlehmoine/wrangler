package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AcpJsonAgents
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.EventLog
import io.github.mlehmoine.wrangler.agents.acp.AcpUpdates
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.cancel
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AgentsTest {
    @Test fun parsesAcpJsonLikeTheSubscriptionPlugin() {
        val agents = AcpJsonAgents.parse(
            """
            {
              "agent_servers": {
                "Claude Subscription": {
                  "command": "/opt/node/bin/node",
                  "args": ["/opt/node/lib/node_modules/npm/bin/npx-cli.js", "-y", "@agentclientprotocol/claude-agent-acp@0.100.0"],
                  "env": {"PATH": "/opt/node/bin:/usr/bin"},
                  "use_idea_mcp": true
                },
                "Broken": {"args": []}
              }
            }
            """.trimIndent()
        )
        val a = agents.single()
        assertEquals("acp.json:Claude Subscription", a.id)
        assertEquals("Claude Subscription (acp.json)", a.displayName)
        assertEquals("/opt/node/bin/node", a.command.command)
        assertEquals(3, a.command.args.size)
        assertEquals("/opt/node/bin:/usr/bin", a.command.env["PATH"])
        assertEquals(emptyList(), AcpJsonAgents.parse("""{"other": 1}"""))
    }

    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    /**
     * Claude Code's ACP adapter turns each TodoWrite into a `plan` update. Wrangler doesn't advertise plan operations,
     * so it gets this plain form (claude-agent-acp 0.107.0, plans.js / tools.js).
     */
    @Test fun claudeCodeTodoListsArePlanUpdates() {
        val events = AcpUpdates.map(obj("""{"sessionUpdate": "plan", "entries": [
            {"content": "Read the cart code", "status": "completed", "priority": "medium"},
            {"content": "Fix the total", "status": "in_progress", "priority": "medium"},
            {"content": "Run the tests", "status": "pending", "priority": "medium"}]}"""))
        val plan = (events.single() as AgentEvent.PlanUpdated).items
        assertEquals(listOf("completed", "in_progress", "pending"), plan.map { it.status })
        assertEquals("Fix the total", io.github.mlehmoine.wrangler.agents.SessionManager.planProgress(plan)!!.current)
        // An empty list clears the plan.
        assertEquals(emptyList(), (AcpUpdates.map(obj("""{"sessionUpdate": "plan", "entries": []}""")).single() as AgentEvent.PlanUpdated).items)
    }

    @Test fun accountFromAuthNotificationsDropsPersonalData() {
        val std = AcpUpdates.account("auth/status_update", obj(
            """{"state":"authenticated","accounts":[{"label":"Claude Team","active":true,"email":"someone@example.com","organization":"Org","_meta":{"claudeCode":{"kind":"account","plan":"team"}}}]}"""
        ))!!
        assertEquals(AgentEvent.Account("Claude Team", "account", subscription = true, t = std.t), std)
        val legacy = AcpUpdates.account("_auth/status_update", obj(
            """{"authStatus":{"kind":"account","label":"Claude Team","account":{"plan":"team","email":"someone@example.com"}}}"""
        ))!!
        assertTrue(legacy.subscription)
        val apiKey = AcpUpdates.account("auth/status_update", obj(
            """{"state":"authenticated","accounts":[{"label":"API key","active":true,"_meta":{"claudeCode":{"kind":"apiKey"}}}]}"""
        ))!!
        assertFalse(apiKey.subscription)
        val loggedOut = AcpUpdates.account("auth/status_update", obj("""{"state":"unauthenticated","accounts":[]}"""))!!
        assertFalse(loggedOut.authenticated)

        // Nothing personal reaches the event log.
        val line = EventLog.JSON.encodeToString(AgentEvent.serializer(), std)
        assertFalse("example.com" in line || "Org" in line, line)

        // A non-subscription login is called out in the transcript.
        val chat = ChatReducer().applyAll(listOf(apiKey))
        assertNotNull(chat.items.filterIsInstance<ChatItem.SystemNote>().singleOrNull { it.error })
        assertEquals(apiKey, chat.account)
    }

    @Test fun terminalSignInLineQuotesAndDropsBadNames() {
        val request = io.github.mlehmoine.wrangler.agents.SignInRequest("Agent", emptyList(), listOf("/opt/my agent", "--acp"),
            env = mapOf("OPENAI_API_KEY" to "sk-secret", "GITHUB_TOKEN" to "t", "HTTPS_PROXY" to "http://u:pw@p", "HOME_DIR" to "/h"))
        val method = io.github.mlehmoine.wrangler.agents.AuthMethod(
            "login", "Log in", type = "terminal", args = listOf("--login", "it's"),
            env = mapOf("MODE" to "a b", "X=1; rm -rf ~; Y" to "v"),
        )
        assertEquals("HOME_DIR=/h MODE='a b' '/opt/my agent' --acp --login 'it'\\''s'",
            io.github.mlehmoine.wrangler.ui.AgentSignIn.commandLine(request, method, windows = false))
        assertEquals("\$env:HOME_DIR='/h'; \$env:MODE='a b'; & '/opt/my agent' '--acp' '--login' 'it''s'",
            io.github.mlehmoine.wrangler.ui.AgentSignIn.commandLine(request, method, windows = true))
    }

    @Test fun eventLogKeepsAgentSessionIdsInsideItsDirectory() {
        val dir = java.nio.file.Files.createTempDirectory("wrangler-log")
        val log = EventLog(dir)
        for (id in listOf("../../evil", "a/b", "..", "C:\\x")) {
            assertEquals(dir, log.file(id).parent, id)
        }
        assertEquals("abc-123.jsonl", log.file("abc-123").fileName.toString())
    }

    @Test fun requestsAfterTheAgentHasGoneFailInsteadOfWaiting() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            val rpc = io.github.mlehmoine.wrangler.agents.acp.JsonRpcConnection(
                java.io.ByteArrayInputStream(ByteArray(0)), java.io.ByteArrayOutputStream(), scope,
                onRequest = { _, _ -> kotlinx.serialization.json.JsonNull }, onNotification = { _, _ -> },
            )
            rpc.start()
            kotlinx.coroutines.delay(200)   // the reader sees end of input and closes
            val e = kotlin.test.assertFailsWith<io.github.mlehmoine.wrangler.agents.acp.RpcException> {
                kotlinx.coroutines.withTimeout(5_000) { rpc.request("session/prompt", kotlinx.serialization.json.JsonObject(emptyMap())) }
            }
            assertEquals(io.github.mlehmoine.wrangler.agents.acp.JsonRpcConnection.CONNECTION_CLOSED, e.code)
        } finally {
            scope.cancel()
        }
    }

    @Test fun eventTimesSurviveTheLogEvenWhenWrittenAtOnce() {
        val dir = java.nio.file.Files.createTempDirectory("wrangler-log")
        val log = EventLog(dir.resolve("t_1"), legacyDir = dir)
        val started = AgentEvent.ToolCallStarted("c1", "read", "Read file")   // t = now, logged in the same millisecond
        log.append("s1", listOf(started))
        Thread.sleep(5)
        assertEquals(started.t, log.read("s1").single().t)
    }

    @Test fun logsArePerTaskAndOldSharedLogsStillRead() {
        val dir = java.nio.file.Files.createTempDirectory("wrangler-log")
        EventLog(dir).append("old", listOf(AgentEvent.UserMessage("before", t = 1)))
        val a = EventLog(dir.resolve("t_a"), legacyDir = dir)
        val b = EventLog(dir.resolve("t_b"), legacyDir = dir)
        a.append("1", listOf(AgentEvent.UserMessage("from a", t = 2)))
        b.append("1", listOf(AgentEvent.UserMessage("from b", t = 3)))
        assertEquals(listOf("from a"), a.read("1").map { (it as AgentEvent.UserMessage).text })
        assertEquals(listOf("from b"), b.read("1").map { (it as AgentEvent.UserMessage).text })
        assertEquals(listOf("before"), a.read("old").map { (it as AgentEvent.UserMessage).text })
        // Resuming that old session appends to it: its history comes along.
        a.append("old", listOf(AgentEvent.UserMessage("after", t = 4)))
        assertEquals(listOf("before", "after"), a.read("old").map { (it as AgentEvent.UserMessage).text })
    }

    @Test fun anEndedSessionLeavesNoLiveQuestionsOrRunningTools() {
        val state = ChatReducer().applyAll(listOf(
            AgentEvent.SessionStarted("s1", "a"),
            AgentEvent.TurnStarted(),
            AgentEvent.ToolCallStarted("c1", "execute", "npm test", io.github.mlehmoine.wrangler.agents.ToolStatus.IN_PROGRESS),
            AgentEvent.PermissionRequested("p1", "c1", "Run npm test?", "execute", emptyList()),
            AgentEvent.SessionEnded(io.github.mlehmoine.wrangler.agents.EndReason.STOPPED),
        ))
        assertTrue(state.pendingPermissions.isEmpty())
        assertTrue(state.items.filterIsInstance<ChatItem.ToolCard>().all { it.status.finished })
        // A session cut off without an end event (the IDE was killed) is closed by the next one.
        val crashed = ChatReducer().applyAll(listOf(
            AgentEvent.SessionStarted("s1", "a"),
            AgentEvent.PermissionRequested("p1", null, "Run it?", "execute", emptyList()),
            AgentEvent.SessionStarted("s2", "a"),
        ))
        assertTrue(crashed.pendingPermissions.isEmpty())
        // A new session may reuse the agent's ids: its tool gets its own card.
        val next = ChatReducer().applyAll(listOf(
            AgentEvent.SessionStarted("s1", "a"), AgentEvent.ToolCallStarted("1", "read", "First"),
            AgentEvent.SessionStarted("s2", "a"), AgentEvent.ToolCallStarted("1", "read", "Second"),
        ))
        assertEquals(listOf("First", "Second"), next.items.filterIsInstance<ChatItem.ToolCard>().map { it.title })
    }
}
