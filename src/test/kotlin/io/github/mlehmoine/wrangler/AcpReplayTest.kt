package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.EventLog
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.agents.ToolStatus
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatReducer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replays recordings of the real Claude Code ACP adapter (src/test/resources/acp, recorded in the M2 spike)
 * against Wrangler's ACP client. The fake agent checks the client sends the same requests in the same order.
 */
class AcpReplayTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun tearDown() = scope.cancel()

    private class FakeAgent(fixture: String) {
        val toClient = PipedOutputStream()
        val clientReads = PipedInputStream(toClient, 1 shl 20)
        val fromClientSink = PipedOutputStream()
        private val fromClient = PipedInputStream(fromClientSink, 1 shl 20).bufferedReader()
        private val entries = javaClass.getResource("/acp/$fixture.jsonl")!!.readText().lines().filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
        val errors = mutableListOf<String>()

        fun run() = thread(isDaemon = true) {
            val ids = mutableMapOf<Int, Int>()   // recorded client request id → actual id
            try {
                for (e in entries) {
                    val msg = e["msg"]!!.jsonObject
                    val method = (msg["method"] as? JsonPrimitive)?.content
                    if (e["dir"]!!.jsonPrimitive.content == "out") {
                        val line = fromClient.readLine() ?: return@thread
                        val actual = Json.parseToJsonElement(line).jsonObject
                        val actualMethod = (actual["method"] as? JsonPrimitive)?.content
                        if (actualMethod != method) errors += "expected client to send ${method ?: "a response"}, got ${actualMethod ?: "a response"}"
                        if (method != null && msg["id"] != null) ids[msg["id"]!!.jsonPrimitive.int] = actual["id"]!!.jsonPrimitive.int
                        if (method == null) {
                            // Client's answer to a permission request: compare the decision.
                            if (msg["result"] != actual["result"]) errors += "permission answer differs: ${actual["result"]} vs ${msg["result"]}"
                        }
                    } else {
                        val out = if (method == null && msg["id"] != null)
                            JsonObject(msg + ("id" to JsonPrimitive(ids[msg["id"]!!.jsonPrimitive.int] ?: -1))) else msg
                        synchronized(toClient) { toClient.write((out.toString() + "\n").toByteArray()); toClient.flush() }
                    }
                }
            } catch (e: Exception) {
                errors += "fake agent: $e"
            } finally {
                runCatching { toClient.close() }
            }
        }
    }

    private suspend fun connect(agent: FakeAgent, resumeId: String? = null): AcpSession {
        agent.run()
        return AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, resumeId = resumeId)
    }

    @Test fun newSessionWithToolCalls() = runBlocking {
        val agent = FakeAgent("01-new-prompt")
        val session = withTimeout(10_000) { connect(agent) }
        val events = mutableListOf<AgentEvent>()
        val collector = scope.launch { session.events.collect { synchronized(events) { events += it } } }
        withTimeout(10_000) {
            session.sendPrompt("First write a 3-item todo list for this task. Then: read README.md, create hello.txt containing the single line 'hi', and run `ls` to show the files. Keep replies short.")
            session.sendPrompt("Create bye.txt containing 'bye'.")
        }
        agent.toClient.close()
        withTimeout(5_000) { collector.join() }
        assertEquals(emptyList(), agent.errors)

        assertEquals("2c188337-bc5f-4294-af3b-c124159c3f99", session.sessionId)
        val tools = events.filterIsInstance<AgentEvent.ToolCallStarted>()
        assertEquals(listOf("read", "edit", "execute"), tools.take(3).map { it.kind })

        val chat = ChatReducer().applyAll(events)
        val cards = chat.items.filterIsInstance<ChatItem.ToolCard>()
        assertEquals("Read README.md", cards[0].title)
        assertEquals("ls", cards[2].title)
        assertTrue(cards.all { it.status == ToolStatus.COMPLETED }, cards.map { it.status }.toString())
        assertEquals("README.md\nhello.txt", cards[2].output?.removePrefix("```console\n")?.removeSuffix("\n```"))
        assertEquals(2, chat.items.count { it is ChatItem.UserMsg })
        assertTrue(chat.items.filterIsInstance<ChatItem.AssistantMsg>().none { it.streaming })
        assertEquals("auto", chat.currentMode)
        assertEquals(5, chat.modes.size)
        // Models come from the session's config options, as the real adapter reports them.
        assertEquals("default", chat.currentModel)
        assertEquals("Default (Opus 5.5)", chat.models.first { it.id == "default" }.label)
        assertTrue(chat.models.map { it.id }.containsAll(listOf("opus", "sonnet", "haiku")), chat.models.toString())
        assertEquals("default", chat.currentEffort)
        assertEquals(listOf("default", "low", "medium", "high", "xhigh", "max"), chat.efforts.map { it.id })
        assertEquals("Hello.txt creation and README read", chat.title)
        // The fake agent then closes the connection: the session ends cleanly.
        assertEquals(io.github.mlehmoine.wrangler.agents.EndReason.EXITED, (chat.session as SessionState.Ended).reason)
    }

    /**
     * The agent starts `sleep 25` in the background and answers; 25 s after its prompt returned, it carries on by
     * itself to report the command finished. That output is a turn of its own, closed by its cost report.
     */
    @Test fun outputAfterThePromptIsATurnOfItsOwn() = runBlocking {
        val agent = FakeAgent("05-background-turn")
        val session = withTimeout(10_000) { connect(agent) }
        val events = mutableListOf<AgentEvent>()
        val collector = scope.launch { session.events.collect { synchronized(events) { events += it } } }
        withTimeout(10_000) { session.sendPrompt("Run `sleep 25; echo finished-bg` in the background, then say 'started'.") }
        withTimeout(5_000) { collector.join() }
        assertEquals(emptyList(), agent.errors)

        val turns = events.filter { it is AgentEvent.TurnStarted || it is AgentEvent.TurnEnded }
        assertEquals(listOf(AgentEvent.TurnStarted::class, AgentEvent.TurnEnded::class, AgentEvent.TurnStarted::class, AgentEvent.TurnEnded::class),
            turns.map { it::class })
        assertEquals(listOf(false, true), turns.filterIsInstance<AgentEvent.TurnStarted>().map { it.autonomous })
        // The second turn holds the agent's report and ends after it.
        val second = events.subList(events.indexOf(turns[2]), events.indexOf(turns[3]))
        assertEquals("The background command finished with exit code 0.",
            second.filterIsInstance<AgentEvent.AssistantDelta>().joinToString("") { it.text })

        val beforeEnd = events.filter { it !is AgentEvent.SessionEnded }
        assertEquals(SessionState.Idle, SessionState.of(beforeEnd))
        val chat = ChatReducer().applyAll(events)
        assertEquals(listOf("started", "The background command finished with exit code 0."),
            chat.items.filterIsInstance<ChatItem.AssistantMsg>().map { it.markdown })
        assertTrue(chat.items.filterIsInstance<ChatItem.AssistantMsg>().none { it.streaming })
        assertTrue(chat.items.any { it is ChatItem.SystemNote && it.text == "The agent carried on by itself" })
    }

    @Test fun manualModePermissionsAllowAndReject() = runBlocking {
        val agent = FakeAgent("03-manual-permissions")
        val session = withTimeout(10_000) { connect(agent) }
        val events = mutableListOf<AgentEvent>()
        var permissionsSeen = 0
        val collector = scope.launch {
            session.events.collect { e ->
                synchronized(events) { events += e }
                if (e is AgentEvent.PermissionRequested) {
                    // As recorded: allow the edit once, reject the rm.
                    val kind = if (permissionsSeen++ == 0) "allow_once" else "reject_once"
                    session.answerPermission(e.requestId, e.options.first { it.kind == kind }.id)
                }
            }
        }
        withTimeout(10_000) {
            session.setMode("default")
            session.sendPrompt("Use your todo-list tool to track two steps: (1) append a line 'world' to hello.txt, (2) report done. Then do it.")
            session.sendPrompt("Delete bye.txt using rm.")
        }
        agent.toClient.close()
        withTimeout(5_000) { collector.join() }
        assertEquals(emptyList(), agent.errors)

        val perms = events.filterIsInstance<AgentEvent.PermissionRequested>()
        assertEquals(listOf("Edit hello.txt", "rm bye.txt"), perms.map { it.title })
        assertEquals("hi\nworld\n", perms[0].diffs.single().newText)

        // State machine: Working → AwaitingPermission → Working → Idle, per §5.1.
        val upToFirstPermission = events.takeWhile { it !is AgentEvent.PermissionResolved }
        assertEquals(SessionState.AwaitingPermission, SessionState.of(upToFirstPermission))
        assertEquals(SessionState.Working, SessionState.of(events.take(upToFirstPermission.size + 1)))

        val chat = ChatReducer().applyAll(events)
        val cards = chat.items.filterIsInstance<ChatItem.PermissionCard>()
        assertEquals(listOf("Yes", "No"), cards.map { it.outcome })
        assertEquals("default", chat.currentMode)
    }

    @Test fun resumeAfterRestart() = runBlocking {
        val agent = FakeAgent("02-reopen")
        val session = withTimeout(10_000) { connect(agent, resumeId = "2c188337-bc5f-4294-af3b-c124159c3f99") }
        val events = mutableListOf<AgentEvent>()
        val collector = scope.launch { session.events.collect { synchronized(events) { events += it } } }
        withTimeout(10_000) { session.sendPrompt("What file did you create earlier? One sentence.") }
        agent.toClient.close()
        withTimeout(5_000) { collector.join() }
        assertEquals(emptyList(), agent.errors)
        val started = events.filterIsInstance<AgentEvent.SessionStarted>().single()
        assertTrue(started.resumed)
        val answer = ChatReducer().applyAll(events).items.filterIsInstance<ChatItem.AssistantMsg>().last().markdown
        assertTrue("hello.txt" in answer, answer)
    }

    @Test fun eventLogRoundTripsAndCoalesces() {
        val dir = kotlin.io.path.createTempDirectory("wrangler-log")
        val log = EventLog(dir)
        val events = listOf(
            AgentEvent.SessionStarted("s1", "acp", t = 1),
            AgentEvent.AssistantDelta("m1", "Hel", t = 2),
            AgentEvent.AssistantDelta("m1", "lo", t = 3),
            AgentEvent.ToolCallStarted("tc", "edit", "Edit a.txt", t = 4),
            AgentEvent.TurnEnded("end_turn", t = 5),
        )
        log.append("s1", events)
        val back = log.read("s1")
        assertEquals(4, back.size)
        assertEquals("Hello", (back[1] as AgentEvent.AssistantDelta).text)
        assertEquals(ChatReducer().applyAll(events).items.map { it::class }, ChatReducer().applyAll(back).items.map { it::class })
        dir.toFile().deleteRecursively()
    }
}
