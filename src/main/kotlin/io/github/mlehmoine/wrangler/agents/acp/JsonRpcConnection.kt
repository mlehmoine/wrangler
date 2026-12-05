package io.github.mlehmoine.wrangler.agents.acp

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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class RpcException(val code: Int, message: String, val data: JsonElement? = null) : Exception(message)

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
    /** Observes every raw message, e.g. for debugging/recording. */
    private val trace: ((incoming: Boolean, JsonObject) -> Unit)? = null,
) {
    private val reader: BufferedReader = input.bufferedReader(Charsets.UTF_8)
    private val writer: Writer = output.writer(Charsets.UTF_8)
    private val nextId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>()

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
                    trace?.invoke(true, msg)
                    dispatch(msg)
                }
            } finally {
                val closed = RpcException(-32000, "Connection closed")
                pending.values.forEach { it.completeExceptionally(closed) }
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
                send(response)
            }
            method != null -> runCatching { onNotification(method, msg["params"]) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            id != null -> {
                val key = (id as? JsonPrimitive)?.intOrNull ?: return
                val deferred = pending.remove(key) ?: return
                val error = msg["error"] as? JsonObject
                if (error != null) {
                    deferred.completeExceptionally(
                        RpcException(error["code"]?.jsonPrimitive?.int ?: -32603, error["message"]?.jsonPrimitive?.content ?: "error", error["data"])
                    )
                } else {
                    deferred.complete(msg["result"] ?: JsonNull)
                }
            }
        }
    }

    suspend fun request(method: String, params: JsonElement): JsonElement {
        val id = nextId.incrementAndGet()
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
        return try {
            deferred.await()
        } finally {
            pending.remove(id)
        }
    }

    fun notify(method: String, params: JsonElement) {
        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", method); put("params", params) })
    }

    private fun send(msg: JsonObject) {
        trace?.invoke(false, msg)
        synchronized(writer) {
            writer.write(JSON.encodeToString(JsonObject.serializer(), msg))
            writer.write("\n")
            writer.flush()
        }
    }

    fun close() {
        runCatching { synchronized(writer) { writer.close() } }
    }

    private fun errorResponse(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", id)
        put("error", buildJsonObject { put("code", code); put("message", message) })
    }

    companion object {
        val JSON = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    }
}
