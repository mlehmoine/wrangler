package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AcpJsonAgents
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.EventLog
import io.github.mlehmoine.wrangler.agents.acp.AcpUpdates
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
}
