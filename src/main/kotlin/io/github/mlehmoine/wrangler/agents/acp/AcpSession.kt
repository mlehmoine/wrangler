package io.github.mlehmoine.wrangler.agents.acp

import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.AgentEvent
import io.github.mlehmoine.wrangler.agents.AgentSession
import io.github.mlehmoine.wrangler.agents.ClientFileOps
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.JsonFields.str
import io.github.mlehmoine.wrangler.util.Processes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** How to launch an ACP agent: `{command, args, env}` (DESIGN §4.2.1 agent discovery). */
data class AcpCommand(val command: String, val args: List<String>, val env: Map<String, String> = emptyMap())

/**
 * One ACP agent process with one session (DESIGN §4.2.1: one process per session).
 * Wrangler implements the ACP *client* side.
 */
class AcpSession private constructor(
    private val process: Process?,
    private val scope: CoroutineScope,
    private val fileOps: ClientFileOps?,
    private val workingDir: Path,
    private val agentId: String,
    private val agentName: String = agentId,
    private val signIn: (suspend (io.github.mlehmoine.wrangler.agents.SignInRequest) -> io.github.mlehmoine.wrangler.agents.AuthMethod?)? = null,
    private val command: AcpCommand? = null,
    private val mcpServers: List<io.github.mlehmoine.wrangler.agents.McpServer> = emptyList(),
    /** Resuming a session Wrangler has no log of (taken over from the terminal): show its history as it replays. */
    private val replayHistory: Boolean = false,
) : AgentSession {
    override val pid: Long? get() = process?.pid()
    private val channel = Channel<AgentEvent>(Channel.UNLIMITED)
    override val events: Flow<AgentEvent> = channel.receiveAsFlow()

    private lateinit var rpc: JsonRpcConnection
    override lateinit var sessionId: String
        private set
    var agentCapabilities: JsonObject = JsonObject(emptyMap())
        private set

    private val permissions = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val stderrTail = ArrayDeque<String>()

    /** The last lines of stderr (and of stdout that wasn't JSON-RPC), for the message when the agent fails. */
    private fun addTail(line: String) = synchronized(stderrTail) {
        stderrTail.addLast(line)
        while (stderrTail.size > 20) stderrTail.removeFirst()
    }
    @Volatile private var stopping = false
    @Volatile private var suppressUpdates = false
    private val ended = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun emit(e: AgentEvent) { channel.trySend(e) }

    /** Output outside a prompt is a turn of its own (DESIGN §5.3b). */
    private val turns = AutonomousTurns(::emit)
    @Volatile private var quietJob: kotlinx.coroutines.Job? = null

    /** Closes an autonomous turn left open with nothing happening; restarted by each update while one is open. */
    private fun watchQuiet(open: Boolean) {
        quietJob?.cancel()
        quietJob = if (!open) null else scope.launch {
            while (true) {
                kotlinx.coroutines.delay(AutonomousTurns.QUIET_MS)
                if (turns.quiet() || stopping || ended.get()) break
            }
        }
    }

    // ---- Agent → client ------------------------------------------------------------------

    private suspend fun onRequest(method: String, params: JsonElement?): JsonElement {
        val p = params as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "session/request_permission" -> {
                val requestId = "p" + System.nanoTime()
                val deferred = CompletableDeferred<String?>()
                permissions[requestId] = deferred
                watchQuiet(turns.permission(AcpUpdates.permission(requestId, p)))
                val optionId = deferred.await()
                emit(AgentEvent.PermissionResolved(requestId, optionId))
                buildJsonObject {
                    putJsonObject("outcome") {
                        if (optionId == null) put("outcome", "cancelled")
                        else { put("outcome", "selected"); put("optionId", optionId) }
                    }
                }
            }
            "fs/read_text_file" -> {
                val ops = fileOps ?: throw RpcException(-32601, "fs not supported")
                val text = ops.read(Path.of(p.str("path").orEmpty()), (p["line"] as? JsonPrimitive)?.intOrNull, (p["limit"] as? JsonPrimitive)?.intOrNull)
                buildJsonObject { put("content", text) }
            }
            "fs/write_text_file" -> {
                val ops = fileOps ?: throw RpcException(-32601, "fs not supported")
                ops.write(Path.of(p.str("path").orEmpty()), p.str("content").orEmpty())
                JsonNull
            }
            else -> throw RpcException(-32601, "Method not supported: $method")
        }
    }

    private var lastAccount: AgentEvent.Account? = null

    private fun onNotification(method: String, params: JsonElement?) {
        if (method.endsWith("auth/status_update")) {
            val account = AcpUpdates.account(method, params as? JsonObject ?: return) ?: return
            // The adapter sends both notification styles, repeatedly: only report changes.
            if (account.copy(t = 0) != lastAccount?.copy(t = 0)) { lastAccount = account; emit(account) }
            return
        }
        if (method != "session/update" || suppressUpdates) return
        val update = (params as? JsonObject)?.get("update") as? JsonObject ?: return
        val kind = update.str("sessionUpdate")
        watchQuiet(turns.update(kind, AcpUpdates.map(update), endsTurn = kind == "usage_update" && update["cost"] is JsonObject))
    }

    // ---- Client → agent ------------------------------------------------------------------

    override suspend fun sendPrompt(text: String) {
        turns.promptStarted()
        watchQuiet(false)
        emit(AgentEvent.UserMessage(text))
        emit(AgentEvent.TurnStarted())
        // The turn ends as its result arrives, on the reader: before any output the agent sends after it on its own.
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish(stopReason: String) { if (done.compareAndSet(false, true)) turns.promptEnded(AgentEvent.TurnEnded(stopReason)) }
        fun stopReason(result: JsonElement?) = (result as? JsonObject)?.str("stopReason") ?: "end_turn"
        try {
            val result = rpc.request("session/prompt", buildJsonObject {
                put("sessionId", sessionId)
                put("prompt", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
            }) { finish(stopReason(it)) }
            finish(stopReason(result))
        } catch (e: kotlinx.coroutines.CancellationException) {
            finish("cancelled")
            throw e
        } catch (e: Exception) {
            // A prompt cut off by Stop isn't an error worth showing.
            if (!ended.get() && !stopping) emit(AgentEvent.Error(e.message ?: WranglerBundle.message("acpSession.error.promptFailed")))
            finish("error")
        }
    }

    override suspend fun answerPermission(requestId: String, optionId: String?) {
        permissions.remove(requestId)?.complete(optionId)
    }

    /** Id of the model config option, learned from the agent's config options. */
    @Volatile private var modelOptionId: String = "model"
    @Volatile private var effortOptionId: String = "effort"

    private fun emitConfigOptions(configOptions: JsonElement?) {
        AcpUpdates.modelOptionId(configOptions)?.let { modelOptionId = it }
        AcpUpdates.effortOptionId(configOptions)?.let { effortOptionId = it }
        AcpUpdates.model(configOptions)?.let(::emit)
        AcpUpdates.effort(configOptions)?.let(::emit)
    }

    /** `session/set_config_option`; the reply carries every option (a model switch can change the effort levels). */
    private suspend fun setConfigOption(configId: String, value: String): Boolean {
        val result = rpc.request("session/set_config_option", buildJsonObject {
            put("sessionId", sessionId); put("configId", configId); put("value", value)
        }) as? JsonObject
        val options = result?.get("configOptions") as? JsonArray ?: return false
        emitConfigOptions(options)
        return true
    }

    override suspend fun setModel(modelId: String) {
        if (!setConfigOption(modelOptionId, modelId)) emit(AgentEvent.ModelChanged(modelId))
    }

    override suspend fun setEffort(effortId: String) {
        if (!setConfigOption(effortOptionId, effortId)) emit(AgentEvent.EffortChanged(effortId))
    }

    override suspend fun setMode(modeId: String) {
        rpc.request("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", modeId) })
        emit(AgentEvent.ModeChanged(modeId))
    }

    /** `session/cancel`; outstanding permission requests must be answered "cancelled". */
    override suspend fun interrupt() {
        withContext(Dispatchers.IO) { rpc.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) }) }
        permissions.keys.toList().forEach { answerPermission(it, null) }
    }

    /** Close stdin, then terminate the process tree after a grace period. */
    override suspend fun stop() {
        if (stopping) return
        stopping = true
        permissions.keys.toList().forEach { answerPermission(it, null) }
        if (process == null) rpc.close()
        else withContext(Dispatchers.IO) {
            // Children (MCP servers, a shell) as they are now: they outlive the agent otherwise.
            val tree = process.toHandle().descendants().toList()
            // Closing stdin waits for a write in progress, which a hung agent may never let finish: not on this
            // coroutine, which must get to the kill below. Killing it ends that write.
            scope.launch(Dispatchers.IO) { rpc.close() }
            if (!process.waitFor(3, TimeUnit.SECONDS)) Processes.killTree(process)
            // What it left running gets the chance to shut down (an MCP server flushing its state), then is killed.
            Processes.forceAfter(tree.filter { it.isAlive }.onEach { it.destroy() }, graceMs = 1_000)
        }
        end(AgentEvent.SessionEnded(EndReason.STOPPED))
    }

    /** Once only: the process can exit by itself while the user presses Stop. */
    private fun end(e: AgentEvent.SessionEnded) {
        if (!ended.compareAndSet(false, true)) return
        emit(e)
        channel.close()
    }

    private fun onClosed() {
        // Questions the agent asked can't be answered any more: release the coroutines waiting on them.
        permissions.keys.toList().forEach { permissions.remove(it)?.complete(null) }
        if (stopping) return
        scope.launch(Dispatchers.IO) {
            // Its output ended (or was unreadable) but it may still be running: give it a moment, then stop it.
            val code = process?.let {
                if (!runInterruptible { it.waitFor(5, TimeUnit.SECONDS) }) Processes.killTree(it)
                runInterruptible { it.waitFor() }
            }
            val tail = synchronized(stderrTail) { stderrTail.joinToString("\n") }
            end(
                if (code == 0 || process == null) AgentEvent.SessionEnded(EndReason.EXITED, code)
                else AgentEvent.SessionEnded(EndReason.FAILED, code, tail.ifBlank { WranglerBundle.message("acpSession.error.processExited") })
            )
        }
    }

    // ---- Setup ---------------------------------------------------------------------------

    private suspend fun initialize() {
        val result = rpc.request("initialize", buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            putJsonObject("clientCapabilities") {
                putJsonObject("fs") { put("readTextFile", fileOps != null); put("writeTextFile", fileOps != null) }
                put("terminal", false)
                // TODO: declare AIR `asyncTasks` here to be told of background processes (DESIGN §5.3b).
            }
            putJsonObject("clientInfo") { put("name", "wrangler"); put("version", "0.1") }
        }) as? JsonObject ?: throw RpcException(-32603, "initialize returned no result")
        val version = (result["protocolVersion"] as? JsonPrimitive)?.intOrNull
        if (version != PROTOCOL_VERSION)
            throw RpcException(-32603, WranglerBundle.message("acpSession.error.incompatible", version.toString(), PROTOCOL_VERSION.toString()))
        agentCapabilities = result["agentCapabilities"] as? JsonObject ?: JsonObject(emptyMap())
        authMethods = AcpUpdates.authMethods(result["authMethods"])
    }

    private var authMethods: List<io.github.mlehmoine.wrangler.agents.AuthMethod> = emptyList()

    /**
     * Runs [block]; when the agent answers that the user must sign in first (ACP `auth_required`), asks which way,
     * signs in, and runs [block] once more. A sign-in done outside the agent (terminal, environment variable)
     * ends with [io.github.mlehmoine.wrangler.agents.SignInNeeded]: the agent must restart to see it.
     */
    private suspend fun <T> withSignIn(block: suspend () -> T): T {
        try {
            return block()
        } catch (e: RpcException) {
            if (e.code != AUTH_REQUIRED || authMethods.isEmpty() || signIn == null) throw e
        }
        val request = io.github.mlehmoine.wrangler.agents.SignInRequest(
            agentName, authMethods, command?.let { listOf(it.command) + it.args }.orEmpty(), command?.env.orEmpty())
        val method = signIn.invoke(request) ?: throw io.github.mlehmoine.wrangler.agents.SignInNeeded(WranglerBundle.message("acpSession.signIn.required", agentName))
        when (method.type) {
            "terminal" -> throw io.github.mlehmoine.wrangler.agents.SignInNeeded(
                WranglerBundle.message("acpSession.signIn.terminal", agentName))
            "env_var" -> throw io.github.mlehmoine.wrangler.agents.SignInNeeded(
                WranglerBundle.message("acpSession.signIn.envVar", method.vars.joinToString(", "), agentName))
        }
        rpc.request("authenticate", buildJsonObject { put("methodId", method.id) })
        return block()
    }

    private fun sessionParams() = buildJsonObject {
        put("cwd", workingDir.toString())
        put("mcpServers", JsonArray(offeredMcpServers.map { it.toAcp() }))
    }

    /** [mcpServers] this agent can connect to; it's told once about the others. */
    private val offeredMcpServers by lazy {
        val (ok, skipped) = io.github.mlehmoine.wrangler.agents.McpConfig.supported(mcpServers, agentCapabilities)
        if (skipped.isNotEmpty()) emit(AgentEvent.Note(
            WranglerBundle.message("acpSession.note.mcpSkipped", agentName, skipped.map { it.transport.value }.distinct().joinToString(" or "),
                skipped.joinToString(", ") { it.name })))
        ok
    }

    private suspend fun newSession() {
        val result = rpc.request("session/new", sessionParams()) as JsonObject
        sessionId = result.str("sessionId") ?: throw RpcException(-32603, "session/new returned no sessionId")
        emit(AgentEvent.SessionStarted(sessionId, agentId))
        AcpUpdates.modes(result)?.let(::emit)
        emitConfigOptions(result["configOptions"])
    }

    private var announced: String? = null

    /** Once per session: a sign-in runs [reattach] a second time. */
    private fun announce(id: String) {
        if (announced == id) return
        announced = id
        emit(AgentEvent.SessionStarted(id, agentId, resumed = true))
    }

    /** Prefers `session/resume` (no replay; we have our own log), else `session/load` with replay suppressed. */
    private suspend fun reattach(id: String) {
        sessionId = id
        val caps = agentCapabilities["sessionCapabilities"] as? JsonObject
        val params = buildJsonObject { put("sessionId", id); sessionParams().forEach { (k, v) -> put(k, v) } }
        val canLoad = (agentCapabilities["loadSession"] as? JsonPrimitive)?.content == "true"
        val result = when {
            replayHistory && canLoad -> {
                // Started first, so the chat files the replayed history under this session (and logs it).
                announce(id)
                // The replay is history, not the agent at work.
                turns.promptStarted()
                try { rpc.request("session/load", params) } finally { turns.promptEnded() }
            }
            caps?.containsKey("resume") == true -> rpc.request("session/resume", params)
            canLoad -> {
                suppressUpdates = true
                try { rpc.request("session/load", params) } finally { suppressUpdates = false }
            }
            else -> throw RpcException(-32601, WranglerBundle.message("acpSession.error.cannotResume"))
        }
        announce(id)
        (result as? JsonObject)?.let { AcpUpdates.modes(it) }?.let(::emit)
        emitConfigOptions((result as? JsonObject)?.get("configOptions"))
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        /** ACP's `auth_required` error code. */
        const val AUTH_REQUIRED = -32000

        /** Spawns [cmd] in [cwd] and opens a new session, or resumes [resumeId]. */
        suspend fun launch(
            cmd: AcpCommand,
            cwd: Path,
            environment: Map<String, String>,
            scope: CoroutineScope,
            fileOps: ClientFileOps?,
            resumeId: String? = null,
            agentId: String,
            agentName: String = agentId,
            signIn: (suspend (io.github.mlehmoine.wrangler.agents.SignInRequest) -> io.github.mlehmoine.wrangler.agents.AuthMethod?)? = null,
            mcpServers: List<io.github.mlehmoine.wrangler.agents.McpServer> = emptyList(),
            replayHistory: Boolean = false,
        ): AcpSession {
            var started: Process? = null
            try {
                return launchIn(cmd, cwd, environment, scope, fileOps, resumeId, agentId, agentName, signIn, mcpServers, replayHistory) { started = it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancelled just as the session opened: withContext drops the result, so stop the process here.
                started?.let(Processes::killTree)
                throw e
            }
        }

        private suspend fun launchIn(
            cmd: AcpCommand, cwd: Path, environment: Map<String, String>, scope: CoroutineScope, fileOps: ClientFileOps?,
            resumeId: String?, agentId: String, agentName: String,
            signIn: (suspend (io.github.mlehmoine.wrangler.agents.SignInRequest) -> io.github.mlehmoine.wrangler.agents.AuthMethod?)?,
            mcpServers: List<io.github.mlehmoine.wrangler.agents.McpServer>,
            replayHistory: Boolean,
            onStarted: (Process) -> Unit,
        ): AcpSession = withContext(Dispatchers.IO) {
            val process = ProcessBuilder(listOf(cmd.command) + cmd.args)
                .directory(cwd.toFile())
                .also { it.environment().putAll(environment); it.environment().putAll(cmd.env) }
                .start()
            onStarted(process)
            val session = AcpSession(process, scope, fileOps, cwd, agentId, agentName, signIn, cmd, mcpServers, replayHistory)
            // Project closed / plugin unloaded: never leave agent processes behind.
            val onScopeEnd = scope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
                // Ask everything to stop right here (the IDE may be exiting); only the wait and the force-kill go to
                // the background, so the thread closing the window doesn't block.
                if (process.isAlive) {
                    val tree = Processes.signal(process)
                    com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().execute { Processes.finish(process, tree) }
                }
            }
            process.onExit().thenRun { onScopeEnd?.dispose() }
            scope.launch(Dispatchers.IO) {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        session.addTail(line)
                    }
                }
            }
            try {
                session.open(process.inputStream, process.outputStream, resumeId)
            } catch (e: Exception) {
                Processes.killTree(process)
                throw e
            }
            session
        }

        /** For tests: an agent on arbitrary streams. */
        suspend fun connect(
            input: java.io.InputStream, output: java.io.OutputStream, cwd: Path, scope: CoroutineScope,
            fileOps: ClientFileOps? = null, resumeId: String? = null, agentId: String = "test",
            signIn: (suspend (io.github.mlehmoine.wrangler.agents.SignInRequest) -> io.github.mlehmoine.wrangler.agents.AuthMethod?)? = null,
            mcpServers: List<io.github.mlehmoine.wrangler.agents.McpServer> = emptyList(),
            replayHistory: Boolean = false,
        ): AcpSession = AcpSession(null, scope, fileOps, cwd, agentId, signIn = signIn, mcpServers = mcpServers, replayHistory = replayHistory)
            .also { it.open(input, output, resumeId) }
    }

    private suspend fun open(input: java.io.InputStream, output: java.io.OutputStream, resumeId: String?) {
        rpc = JsonRpcConnection(
            input, output, scope,
            onRequest = ::onRequest,
            onNotification = { m, p -> onNotification(m, p) },
            onMalformed = { line -> addTail("malformed: ${line.take(200)}") },
            onClosed = ::onClosed,
        )
        rpc.start()
        initialize()
        withSignIn { if (resumeId != null) reattach(resumeId) else newSession() }
    }
}
