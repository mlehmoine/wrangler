package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.McpConfig
import io.github.mlehmoine.wrangler.agents.McpServer
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import io.github.mlehmoine.wrangler.agents.AgentEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpAndSetupCardTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun parsesMcpJson() {
        val servers = McpConfig.parse("""{
            // Comments and trailing commas, as hand-written files have.
            "mcpServers": {
                "db": {"command": "${'$'}{HOME}/bin/db-mcp", "args": ["--url", "${'$'}{DB_URL:-postgres://localhost}"], "env": {"TOKEN": "${'$'}{TOKEN}"}},
                "web": {"url": "https://example.com/mcp"},
                "stream": {"type": "streamable-http", "url": "https://example.com/s"},
                "events": {"type": "sse", "url": "https://example.com/sse", "headers": {"X-Key": "${'$'}{KEY}"}},
                "broken": {"type": "carrier-pigeon"},
                "nothing": {},
            },
        }""", mapOf("HOME" to "/home/me", "DB_URL" to "", "KEY" to "k"))
        assertEquals(listOf("db", "web", "stream", "events"), servers.map { it.name })
        val db = servers[0]
        assertEquals(McpServer.Transport.STDIO, db.transport)
        assertEquals("/home/me/bin/db-mcp", db.command)
        // An empty variable takes the default; an unset one without a default becomes empty.
        assertEquals(listOf("--url", "postgres://localhost"), db.args)
        assertEquals(mapOf("TOKEN" to ""), db.env)
        assertEquals(McpServer.Transport.HTTP, servers[1].transport)
        assertEquals(McpServer.Transport.HTTP, servers[2].transport)
        assertEquals(mapOf("X-Key" to "k"), servers[3].headers)
        assertEquals(emptyList(), McpConfig.parse("""{"other": 1}""", emptyMap()))
        assertFailsWith<Exception> { McpConfig.parse("not json", emptyMap()) }
    }

    @Test fun onlyTransportsTheAgentSupports() {
        val servers = listOf(
            McpServer("a", McpServer.Transport.STDIO, command = "x"),
            McpServer("b", McpServer.Transport.HTTP, url = "u"),
            McpServer("c", McpServer.Transport.SSE, url = "u"),
        )
        fun names(caps: String) = McpConfig.supported(servers, Json.parseToJsonElement(caps).jsonObject).first.map { it.name }
        assertEquals(listOf("a"), names("{}"))
        assertEquals(listOf("a", "b"), names("""{"mcpCapabilities": {"http": true, "sse": false}}"""))
        assertEquals(listOf("a", "b", "c"), names("""{"mcpCapabilities": {"http": true, "sse": true}}"""))
    }

    @Test fun setupCardFromLog() {
        val card = SetupService.setupCardOf("$ ./setup.sh --fast\nInstalling…\ndone\n\n[exit 0]\n", ToolStatus.COMPLETED, 1_000, 4_000)
        assertEquals("./setup.sh --fast", card.title)
        assertEquals("setup", card.kind)
        assertEquals("Installing…\ndone\n\n[exit 0]", card.output)
        assertEquals(3_000, card.durationMs)
        // Just started: nothing printed yet.
        assertNull(SetupService.setupCardOf("$ ./setup.sh\n", ToolStatus.IN_PROGRESS, 1_000, null).output)
    }

    @Test fun longLogsShowTheirEnd() {
        val log = tmp.newFile("setup.log").toPath()
        Files.writeString(log, "$ ./setup.sh\n" + (1..5000).joinToString("\n") { "line $it é" } + "\nFAILED: missing tool\n")
        val text = SetupService.readTail(log, max = 1000)
        assertTrue(text.startsWith("$ ./setup.sh\n…\n"), text.take(40))
        assertTrue(text.endsWith("FAILED: missing tool\n"))
        assertTrue(text.length < 1100)
        // Short logs are read whole.
        val short = tmp.newFile("short.log").toPath().also { Files.writeString(it, "$ x\nok\n") }
        assertEquals("$ x\nok\n", SetupService.readTail(short))
    }

    @Test fun setupCardSurvivesAgentEvents() {
        val reducer = ChatReducer()
        val card = SetupService.setupCardOf("$ ./setup.sh\n", ToolStatus.IN_PROGRESS, 1, null)
        reducer.setSetup(card)
        val state = reducer.apply(AgentEvent.UserMessage("hi"))
        assertEquals(card, state.setup)
        assertEquals(1, state.items.size)
    }
}
