package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.AuthMethod
import io.github.mlehmoine.wrangler.agents.McpConfig
import io.github.mlehmoine.wrangler.agents.SignInNeeded
import io.github.mlehmoine.wrangler.agents.SignInRequest
import io.github.mlehmoine.wrangler.agents.acp.AcpSession
import io.github.mlehmoine.wrangler.agents.registry.AgentInstaller
import io.github.mlehmoine.wrangler.agents.registry.Platform
import io.github.mlehmoine.wrangler.agents.registry.RegistryAgent
import io.github.mlehmoine.wrangler.agents.registry.RegistryParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ACP Registry agents: the registry format, downloads, and signing in. */
class AgentRegistryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun tearDown() = scope.cancel()

    @Test fun parsesTheRegistry() {
        val agents = RegistryParser.parse("""
            {"version": "1.0.0", "agents": [
              {"id": "gemini", "name": "Gemini CLI", "version": "0.72.0", "description": "Google's official CLI for Gemini",
               "website": "https://geminicli.com",
               "distribution": {"npx": {"package": "@google/gemini-cli@0.72.0", "args": ["--acp"]}}},
              {"id": "goose", "name": "goose", "version": "1.61.1", "repository": "https://github.com/block/goose",
               "distribution": {"binary": {
                 "darwin-aarch64": {"archive": "https://example.com/goose.tar.bz2", "cmd": "./goose", "args": ["acp"], "sha256": "ab"},
                 "linux-x86_64": {"archive": "https://example.com/goose-linux.tar.bz2", "cmd": "./goose", "args": ["acp"]}}}},
              {"id": "fast-agent", "name": "fast-agent", "version": "0.10.66",
               "distribution": {"uvx": {"package": "fast-agent-acp==0.10.66", "args": ["-x"]}}},
              {"id": "no-dist", "name": "Nothing", "version": "1"},
              {"name": "no id", "version": "1", "distribution": {"npx": {"package": "x"}}}
            ]}
        """.trimIndent())
        assertEquals(listOf("gemini", "goose", "fast-agent"), agents.map { it.id })
        val gemini = agents[0]
        assertEquals(RegistryAgent.Package("@google/gemini-cli@0.72.0", listOf("--acp")), gemini.npx)
        assertEquals("https://geminicli.com", gemini.website)
        val goose = agents[1]
        assertEquals(RegistryAgent.Binary("https://example.com/goose.tar.bz2", "./goose", listOf("acp"), sha256 = "ab"), goose.binaries["darwin-aarch64"])
        assertEquals("https://github.com/block/goose", goose.website)
        assertEquals(listOf("binary"), goose.kinds("darwin-aarch64"))
        assertEquals(emptyList(), goose.kinds("windows-x86_64"))
        assertEquals(listOf("uvx"), agents[2].kinds())
    }

    @Test fun platformKeys() {
        assertEquals("darwin-aarch64", Platform.current("Mac OS X", "aarch64"))
        assertEquals("darwin-x86_64", Platform.current("Mac OS X", "x86_64"))
        assertEquals("linux-x86_64", Platform.current("Linux", "amd64"))
        assertEquals("linux-aarch64", Platform.current("Linux", "arm64"))
        assertEquals("windows-x86_64", Platform.current("Windows 11", "amd64"))
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> entries.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun installsChecksAndReusesABinary() {
        val root = tmp.newFolder("agents").toPath()
        val archive = zip("bin/agent" to "#!/bin/sh\necho hi\n", "README" to "x")
        var downloads = 0
        val installer = AgentInstaller(root) { _, to -> downloads++; Files.write(to, archive) }
        val agent = RegistryAgent("my-agent", "My Agent", "1.0.0")
        val binary = RegistryAgent.Binary("https://example.com/my-agent.zip", "./bin/agent", sha256 = sha(archive))
        val progress = mutableListOf<String>()

        val exe = installer.ensure(agent, binary) { progress += it }
        assertEquals(root.resolve("my-agent/1.0.0/bin/agent"), exe)
        assertTrue(Files.isExecutable(exe))
        assertEquals(listOf("Downloading My Agent 1.0.0…"), progress)

        installer.ensure(agent, binary)   // already installed
        assertEquals(1, downloads)

        // A new version replaces the old after the one before it is kept.
        installer.ensure(agent.copy(version = "1.1.0"), binary)
        installer.ensure(agent.copy(version = "1.2.0"), binary)
        assertEquals(setOf("1.1.0", "1.2.0"), Files.list(root.resolve("my-agent")).use { s -> s.map { it.fileName.toString() }.toList().toSet() })
    }

    @Test fun rejectsADownloadWithTheWrongChecksum() {
        val root = tmp.newFolder("agents").toPath()
        val installer = AgentInstaller(root) { _, to -> Files.write(to, zip("agent" to "evil")) }
        val e = assertFailsWith<IllegalStateException> {
            installer.ensure(RegistryAgent("a", "A", "1"), RegistryAgent.Binary("https://example.com/a.zip", "./agent", sha256 = "00"))
        }
        assertTrue("checksum" in e.message!!, e.message)
        assertTrue(Files.list(root).use { s -> s.toList() }.none { it.fileName.toString() == "a" }, "nothing is installed")
    }

    @Test fun refusesACommandOutsideTheInstallDirectory() {
        val installer = AgentInstaller(tmp.newFolder().toPath()) { _, _ -> error("no download expected") }
        assertFailsWith<IllegalArgumentException> {
            installer.ensure(RegistryAgent("a", "A", "1"), RegistryAgent.Binary("https://example.com/a.zip", "../../bin/sh"))
        }
    }

    @Test fun registryIdsAndVersionsStayInsideTheInstallRoot() {
        val root = tmp.newFolder("agents").toPath()
        val keep = Files.writeString(root.resolve("other-agent"), "keep")
        val installer = AgentInstaller(root) { _, to -> Files.writeString(to, "#!/bin/sh\n") }
        val exe = installer.ensure(RegistryAgent("..", "Dots", ".."), RegistryAgent.Binary("https://example.com/agent", "agent"))
        assertTrue(exe.startsWith(root) && exe.parent.parent.parent == root, exe.toString())
        assertTrue(Files.exists(keep))
        assertEquals("_..", AgentInstaller.safe(".."))
        assertEquals("a_b", AgentInstaller.safe("a/b"))
    }

    @Test fun refusesACommandThatLinksOutOfTheArchive() {
        val src = tmp.newFolder("linksrc").toPath()
        Files.createSymbolicLink(src.resolve("agent"), Path.of("/bin/sh"))
        val tarball = tmp.root.toPath().resolve("link.tar.gz")
        assertEquals(0, ProcessBuilder("tar", "-czf", tarball.toString(), "-C", src.toString(), "agent").inheritIO().start().waitFor())
        val installer = AgentInstaller(tmp.newFolder("linkagents").toPath()) { _, to -> Files.copy(tarball, to) }
        assertFailsWith<IllegalStateException> {
            installer.ensure(RegistryAgent("l", "L", "1"), RegistryAgent.Binary("https://example.com/link.tar.gz", "agent"))
        }
    }

    @Test fun unpacksTarballs() {
        val src = tmp.newFolder("src").toPath()
        Files.writeString(Files.createDirectories(src.resolve("dist")).resolve("agent"), "#!/bin/sh\n")
        val tarball = tmp.root.toPath().resolve("agent.tar.gz")
        val p = ProcessBuilder("tar", "-czf", tarball.toString(), "-C", src.toString(), "dist").inheritIO().start()
        assertEquals(0, p.waitFor())
        val installer = AgentInstaller(tmp.newFolder("agents").toPath()) { _, to -> Files.copy(tarball, to) }
        val exe = installer.ensure(RegistryAgent("t", "T", "2"), RegistryAgent.Binary("https://example.com/agent.tar.gz", "./dist/agent"))
        assertTrue(Files.isExecutable(exe))
    }

    @Test fun aDownloadThatIsTheExecutableItself() {
        val installer = AgentInstaller(tmp.newFolder("agents").toPath()) { _, to -> Files.writeString(to, "#!/bin/sh\n") }
        val exe = installer.ensure(RegistryAgent("muse", "Muse", "1"),
            RegistryAgent.Binary("https://example.com/download/?file=muse-macos", "./muse"))
        assertEquals("muse", exe.fileName.toString())
        assertTrue(Files.isExecutable(exe))
    }

    /** A scripted agent: answers each client request with [reply] (method → result or error). */
    private class ScriptedAgent(
        /** Lines (notifications) the agent sends before answering a request. */
        private val before: (method: String) -> List<String> = { emptyList() },
        private val reply: (method: String, attempt: Int) -> JsonObject,
    ) {
        val toClient = PipedOutputStream()
        val clientReads = PipedInputStream(toClient, 1 shl 16)
        val fromClientSink = PipedOutputStream()
        private val fromClient = PipedInputStream(fromClientSink, 1 shl 16).bufferedReader()
        val calls = mutableListOf<String>()
        /** Each request's params, by method (the last one). */
        val params = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()

        fun run() = thread(isDaemon = true) {
            val attempts = mutableMapOf<String, Int>()
            while (true) {
                val line = fromClient.readLine() ?: break
                val msg = Json.parseToJsonElement(line).jsonObject
                val method = (msg["method"] as? JsonPrimitive)?.content ?: continue
                val id = msg["id"] ?: continue
                synchronized(calls) { calls += method }
                (msg["params"] as? JsonObject)?.let { params[method] = it }
                val n = attempts.merge(method, 1, Int::plus)!!
                before(method).forEach { toClient.write((it + "\n").toByteArray()) }
                val out = JsonObject(mapOf("jsonrpc" to JsonPrimitive("2.0"), "id" to id) + reply(method, n))
                toClient.write((out.toString() + "\n").toByteArray()); toClient.flush()
            }
        }
    }

    private fun result(json: String) = mapOf("result" to Json.parseToJsonElement(json)).let(::JsonObject)
    private fun authRequired() = mapOf("error" to Json.parseToJsonElement("""{"code": -32000, "message": "Authentication required"}""")).let(::JsonObject)

    private val initResult = """{"protocolVersion": 1, "agentCapabilities": {}, "authMethods": [
        {"id": "oauth", "name": "Log in with Google", "description": "Opens your browser"},
        {"id": "login", "name": "Log in in a terminal", "type": "terminal", "args": ["--login"]},
        {"id": "key", "name": "Use an API key", "type": "env_var", "vars": [{"name": "GEMINI_API_KEY"}]}]}"""

    private fun signInAgent() = ScriptedAgent { method, n ->
        when (method) {
            "initialize" -> result(initResult)
            "session/new" -> if (n == 1) authRequired() else result("""{"sessionId": "s1"}""")
            "authenticate" -> result("{}")
            else -> result("{}")
        }
    }

    @Test fun signsInWhenTheAgentAsks() = runBlocking {
        val agent = signInAgent().also { it.run() }
        var asked: SignInRequest? = null
        val session = withTimeout(10_000) {
            AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, signIn = { r -> asked = r; r.methods.first() })
        }
        assertEquals("s1", session.sessionId)
        assertEquals(listOf("initialize", "session/new", "authenticate", "session/new"), agent.calls)
        val methods = asked!!.methods
        assertEquals(listOf("agent", "terminal", "env_var"), methods.map { it.type })
        assertEquals(listOf("--login"), methods[1].args)
        assertEquals(listOf("GEMINI_API_KEY"), methods[2].vars)
    }

    @Test fun signInOutsideTheAgentAsksToTryAgain() = runBlocking {
        for ((pick, expected) in listOf<Pair<(List<AuthMethod>) -> AuthMethod?, String>>(
            { m: List<AuthMethod> -> m[1] } to "in the terminal",
            { m: List<AuthMethod> -> m[2] } to "GEMINI_API_KEY",
            { _: List<AuthMethod> -> null } to "needs you to sign in",
        )) {
            val agent = signInAgent().also { it.run() }
            val e = assertFailsWith<SignInNeeded> {
                withTimeout(10_000) {
                    AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, signIn = { r -> pick(r.methods) })
                }
            }
            assertTrue(expected in e.message!!, e.message)
            assertTrue("authenticate" !in agent.calls)
        }
    }

    @Test fun withoutASignInHandlerTheErrorIsReported() = runBlocking {
        val agent = signInAgent().also { it.run() }
        val e = assertFailsWith<io.github.mlehmoine.wrangler.agents.acp.RpcException> {
            withTimeout(10_000) { AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope) }
        }
        assertEquals(-32000, e.code)
        assertNull(agent.calls.firstOrNull { it == "authenticate" })
    }

    @Test fun passesTheMcpServersTheAgentCanUse() = runBlocking {
        val agent = ScriptedAgent { method, _ ->
            when (method) {
                "initialize" -> result("""{"protocolVersion": 1, "agentCapabilities": {"mcpCapabilities": {"http": true}}}""")
                "session/new" -> result("""{"sessionId": "s1"}""")
                else -> result("{}")
            }
        }.also { it.run() }
        val servers = McpConfig.parse("""{"mcpServers": {
            "files": {"command": "npx", "args": ["-y", "files-mcp"], "env": {"ROOT": "/w"}},
            "docs": {"type": "http", "url": "https://docs.example.com/mcp", "headers": {"Authorization": "Bearer t"}},
            "old": {"type": "sse", "url": "https://old.example.com/sse"}
        }}""", emptyMap())
        val session = withTimeout(10_000) {
            AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, mcpServers = servers)
        }
        val sent = agent.params.getValue("session/new")["mcpServers"] as kotlinx.serialization.json.JsonArray
        assertEquals(
            Json.parseToJsonElement("""[
                {"name": "files", "command": "npx", "args": ["-y", "files-mcp"], "env": [{"name": "ROOT", "value": "/w"}]},
                {"name": "docs", "type": "http", "url": "https://docs.example.com/mcp", "headers": [{"name": "Authorization", "value": "Bearer t"}]}
            ]"""),
            sent,
        )
        val note = withTimeout(10_000) { session.events.first { it is AgentEvent.Note } } as AgentEvent.Note
        assertTrue("sse" in note.text && "old" in note.text, note.text)
    }

    @Test fun aTakeOverShowsTheReplayedHistory() = runBlocking {
        fun update(json: String) = """{"jsonrpc": "2.0", "method": "session/update", "params": {"sessionId": "cli-1", "update": $json}}"""
        val agent = ScriptedAgent(
            before = { m -> if (m == "session/load") listOf(
                update("""{"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "fix the cart"}}"""),
                update("""{"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "Done."}}"""),
            ) else emptyList() },
        ) { method, _ ->
            when (method) {
                // It could resume without replay, but a take-over needs the history.
                "initialize" -> result("""{"protocolVersion": 1, "agentCapabilities": {"loadSession": true, "sessionCapabilities": {"resume": {}}}}""")
                else -> result("{}")
            }
        }.also { it.run() }
        val session = withTimeout(10_000) {
            AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, resumeId = "cli-1", replayHistory = true)
        }
        assertEquals(listOf("initialize", "session/load"), agent.calls)
        val events = withTimeout(10_000) { session.events.take(3).toList() }
        assertTrue(events[0] is AgentEvent.SessionStarted, events.toString())
        assertEquals("fix the cart", (events[1] as AgentEvent.UserMessage).text)
        assertEquals("Done.", (events[2] as AgentEvent.AssistantDelta).text)
    }

    /** Without a `plan` client capability, Claude Code's adapter sends its todo lists as plain `plan` updates, which Wrangler reads. */
    @Test fun wranglerAsksForPlainPlanUpdates() = runBlocking {
        val agent = ScriptedAgent { method, _ ->
            when (method) {
                "initialize" -> result("""{"protocolVersion": 1, "agentCapabilities": {}}""")
                "session/new" -> result("""{"sessionId": "s1"}""")
                else -> result("{}")
            }
        }.also { it.run() }
        withTimeout(10_000) { AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope) }
        val caps = agent.params.getValue("initialize")["clientCapabilities"] as JsonObject
        assertNull(caps["plan"])
    }

    @Test fun anOrdinaryResumeHidesTheReplay() = runBlocking {
        val agent = ScriptedAgent { method, _ ->
            when (method) {
                "initialize" -> result("""{"protocolVersion": 1, "agentCapabilities": {"loadSession": true, "sessionCapabilities": {"resume": {}}}}""")
                else -> result("{}")
            }
        }.also { it.run() }
        withTimeout(10_000) { AcpSession.connect(agent.clientReads, agent.fromClientSink, Path.of("/work"), scope, resumeId = "s9") }
        assertEquals(listOf("initialize", "session/resume"), agent.calls)
    }
}
