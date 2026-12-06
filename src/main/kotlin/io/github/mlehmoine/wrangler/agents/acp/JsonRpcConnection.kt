package io.github.mlehmoine.wrangler.agents.acp

import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class RpcException(val code: Int, message: String) : Exception(message)

/**
 * JSON-RPC 2.0, one message per line (ACP stdio transport). Malformed lines are reported via [onMalformed]
 * and skipped, never fatal (DESIGN §4.2.1 failure handling).
 */
class JsonRpcConnection(
    input: InputStream,
    output: OutputStream,
    private val scope: CoroutineScope,
    private val onRequest: suspend (method: String, params: JsonElement?) -> JsonElement,
    private val onNotification: suspend (method: String, params: JsonElement?) -> Unit,
    private val onMalformed: (String) -> Unit = {},
    private val onClosed: () -> Unit = {},
) {
    private val reader: BufferedReader = input.bufferedReader(Charsets.UTF_8)
    private val writer: Writer = output.writer(Charsets.UTF_8)
    private val nextId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>()
    private val resultHooks = ConcurrentHashMap<Int, (JsonElement) -> Unit>()
    /** Set once the agent's output has ended: no reply can come any more. */
    @Volatile private var closed = false

    fun start() {
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val line = runInterruptible { reader.readLine() } ?: break
                    if (line.isBlank()) continue
                    val msg = try {
                        JSON.parseToJsonElement(line) as? JsonObject
                    } catch (e: Exception) {
                        null
                    }
                    if (msg == null) { onMalformed(line); continue }
                    // A message of the wrong shape is skipped like an unparseable line: it mustn't end the connection.
                    try { dispatch(msg) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { onMalformed(line) }
                }
            } finally {
                closed = true
                pending.values.forEach { it.completeExceptionally(connectionClosed()) }
                pending.clear()
                onClosed()
            }
        }
    }

    /** Requests run concurrently (they may wait on the user); notifications run inline so their order is kept. */
    private suspend fun dispatch(msg: JsonObject) {
        val method = (msg["method"] as? JsonPrimitive)?.content
        val id = msg["id"]
        when {
            method != null && id != null && id !is JsonNull -> scope.launch {
                val response = try {
                    buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", onRequest(method, msg["params"])) }
                } catch (e: RpcException) {
                    errorResponse(id, e.code, e.message ?: "error")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errorResponse(id, -32603, e.message ?: e.toString())
                }
                // The agent may be gone by now (e.g. stopped while a permission question was open).
                runCatching { sendOnIo(response) }
            }
            method != null -> runCatching { onNotification(method, msg["params"]) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            id != null -> {
                val key = (id as? JsonPrimitive)?.intOrNull ?: return
                val deferred = pending.remove(key) ?: return
                val error = msg["error"] as? JsonObject
                if (error != null) {
                    deferred.completeExceptionally(
                        RpcException((error["code"] as? JsonPrimitive)?.intOrNull ?: -32603, (error["message"] as? JsonPrimitive)?.content ?: WranglerBundle.message("jsonRpcConnection.error.unknown"))
                    )
                } else {
                    val result = msg["result"] ?: JsonNull
                    resultHooks.remove(key)?.let { hook -> runCatching { hook(result) } }
                    deferred.complete(result)
                }
            }
        }
    }

    /**
     * Sends a request and waits for its result. [onResult] runs on the reader as the result arrives, before any
     * message after it is handled: for what must happen in order with the messages that follow.
     */
    suspend fun request(method: String, params: JsonElement, onResult: ((JsonElement) -> Unit)? = null): JsonElement {
        val id = nextId.incrementAndGet()
        val deferred = CompletableDeferred<JsonElement>()
        onResult?.let { resultHooks[id] = it }
        pending[id] = deferred
        return try {
            // Checked after registering: either this sees the close, or the reader's cleanup sees this request.
            if (closed) throw connectionClosed()
            try {
                sendOnIo(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
            } catch (e: java.io.IOException) {
                throw RpcException(CONNECTION_CLOSED, WranglerBundle.message("jsonRpcConnection.error.closedWithReason", e.message.orEmpty()))
            }
            deferred.await()
        } finally {
            pending.remove(id)
            resultHooks.remove(id)
        }
    }

    fun notify(method: String, params: JsonElement) {
        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", method); put("params", params) })
    }

    /** A write blocks while the agent isn't reading (its stdin pipe is full): never on a thread of the Default pool. */
    private suspend fun sendOnIo(msg: JsonObject) = kotlinx.coroutines.withContext(Dispatchers.IO) { send(msg) }

    private fun send(msg: JsonObject) {
        synchronized(writer) {
            writer.write(JSON.encodeToString(JsonObject.serializer(), msg))
            writer.write("\n")
            writer.flush()
        }
    }

    fun close() {
        runCatching { synchronized(writer) { writer.close() } }
    }

    private fun connectionClosed() = RpcException(CONNECTION_CLOSED, WranglerBundle.message("jsonRpcConnection.error.closed"))

    private fun errorResponse(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        put("error", buildJsonObject { put("code", code); put("message", message) })
    }

    companion object {
        /** Our own code (JSON-RPC's implementation-defined range) for "the agent went away"; not ACP's -32000 auth_required. */
        const val CONNECTION_CLOSED = -32099
        val JSON = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    }
}
