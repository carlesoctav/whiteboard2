package com.whiteboard2.app.agent

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal class AcpException(val code: Int, message: String) : IOException(message)

/**
 * The app's side of the Agent Client Protocol: JSON-RPC, one message per line. The callbacks run on the
 * reading thread, in the order of the messages.
 */
internal class AcpConnection(
    input: InputStream,
    private val output: OutputStream,
    private val onUpdate: (JsonObject) -> Unit,
    private val isAllowed: (toolTitle: String) -> Boolean,
    private val onClosed: () -> Unit,
) {
    private val nextId = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    @Volatile private var isClosed = false

    init {
        thread(name = "agent-acp", isDaemon = true) {
            try {
                input.bufferedReader().forEachLine { line ->
                    // agy also prints log lines.
                    runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()?.let(::onMessage)
                }
            } catch (_: IOException) {
                // The process was stopped.
            }
            isClosed = true
            failWaiting()
            onClosed()
        }
    }

    suspend fun request(method: String, params: JsonObject): JsonObject {
        val id = nextId.incrementAndGet()
        val answer = CompletableDeferred<JsonObject>()
        waiting[id] = answer
        try {
            send(method, params, id)
            if (isClosed) failWaiting()
            return answer.await()
        } finally {
            waiting.remove(id)
        }
    }

    suspend fun notify(method: String, params: JsonObject) = send(method, params, id = null)

    private suspend fun send(method: String, params: JsonObject, id: Int?) = withContext(Dispatchers.IO) {
        write(
            buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                put("method", method)
                put("params", params)
            },
        )
    }

    private fun write(message: JsonObject) = synchronized(output) {
        output.write("$message\n".toByteArray())
        output.flush()
    }

    private fun failWaiting() {
        for (answer in waiting.values) answer.completeExceptionally(IOException("The agent stopped"))
    }

    private fun onMessage(message: JsonObject) {
        val method = message.text("method")
        val id = message["id"]
        when {
            method == null -> onAnswer(message)
            method == "session/update" -> (message["params"] as? JsonObject)?.get("update")?.let { onUpdate(it.jsonObject) }
            id == null -> Unit
            method == "session/request_permission" -> answerPermission(id, message["params"] as? JsonObject)
            else -> answer(id) { putJsonObject("error") { put("code", -32601); put("message", "Not supported") } }
        }
    }

    private fun onAnswer(message: JsonObject) {
        val answer = waiting[runCatching { message["id"]?.jsonPrimitive?.int }.getOrNull() ?: return] ?: return
        val error = message["error"] as? JsonObject
        if (error == null) {
            answer.complete(message["result"] as? JsonObject ?: JsonObject(emptyMap()))
        } else {
            val code = error.text("code")?.toIntOrNull() ?: 0
            answer.completeExceptionally(AcpException(code, error.text("message") ?: "Unknown error"))
        }
    }

    private fun answerPermission(id: JsonElement, params: JsonObject?) {
        val title = (params?.get("toolCall") as? JsonObject)?.text("title").orEmpty()
        val wantedKind = if (isAllowed(title)) "allow_once" else "reject_once"
        val option = (params?.get("options") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .find { it.text("kind") == wantedKind }?.text("optionId")
        answer(id) {
            putJsonObject("result") {
                putJsonObject("outcome") {
                    put("outcome", if (option == null) "cancelled" else "selected")
                    if (option != null) put("optionId", option)
                }
            }
        }
    }

    private fun answer(id: JsonElement, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        try {
            write(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); build() })
        } catch (_: IOException) {
            // The agent is gone; the reading thread notices that too.
        }
    }
}
