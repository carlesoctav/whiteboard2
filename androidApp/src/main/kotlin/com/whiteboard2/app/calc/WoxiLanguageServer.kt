package com.whiteboard2.app.calc

import com.whiteboard2.calc.WoxiForm
import com.whiteboard2.calc.WoxiFunctionHelp
import com.whiteboard2.calc.WoxiOption
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Asks `woxi lsp` for function names and their parameters. The process starts with the first question,
 * and again if it has ended, because Android may kill it to free memory.
 *
 * Without an answer the functions return nothing, so that typing goes on without suggestions.
 */
class WoxiLanguageServer(private val executable: File) : AutoCloseable {
    private val mutex = Mutex()
    private var process: Process? = null
    private var lastId = 0
    private val knownFunctions = HashMap<String, WoxiFunctionHelp?>()

    @Volatile
    private var closed = false

    /** The names that start with [prefix], in the order of the server. */
    suspend fun complete(prefix: String): List<String> = mutex.withLock {
        val result = ask("textDocument/completion", prefix) ?: return emptyList()
        val items = (result as? JsonObject)?.get("items") ?: result
        (items as? JsonArray).orEmpty().map { it.jsonObject.getValue("label").jsonPrimitive.content }
    }

    /** The parameters of [function], or null if Woxi does not know it. */
    suspend fun help(function: String): WoxiFunctionHelp? = mutex.withLock {
        if (function in knownFunctions) return knownFunctions[function]
        val result = ask("textDocument/signatureHelp", "$function[") ?: return null
        val help = (result as? JsonObject)?.let(::parseHelp)
        knownFunctions[function] = help
        help
    }

    /** Returns at once. The process ends when the running question, if any, has its answer. */
    @OptIn(DelicateCoroutinesApi::class)
    override fun close() {
        closed = true
        GlobalScope.launch(Dispatchers.IO) { mutex.withLock { stop() } }
    }

    // Call with the mutex held.
    private suspend fun ask(method: String, text: String): JsonElement? {
        // Not cancellable: an answer that nobody has read would be taken for the answer to the next question.
        return withContext(NonCancellable + Dispatchers.IO) {
            repeat(ATTEMPTS) {
                if (closed) return@withContext null
                val watchdog = CoroutineScope(Dispatchers.Default).launch {
                    delay(TIMEOUT_MS)
                    process?.destroyForcibly() // ends the blocking read below
                }
                try {
                    val server = process?.takeIf { it.isAlive } ?: start()
                    notify(server, "textDocument/didChange", buildJsonObject {
                        putJsonObject("textDocument") {
                            put("uri", URI)
                            put("version", ++lastId)
                        }
                        put("contentChanges", JsonArray(listOf(buildJsonObject { put("text", text) })))
                    })
                    return@withContext request(server, method, buildJsonObject {
                        putJsonObject("textDocument") { put("uri", URI) }
                        putJsonObject("position") {
                            put("line", 0)
                            put("character", text.length)
                        }
                    })
                } catch (_: IOException) {
                    stop()
                } finally {
                    watchdog.cancel()
                }
            }
            null
        }
    }

    private fun start(): Process {
        stop()
        val server = ProcessBuilder(executable.path, "lsp").redirectError(File("/dev/null")).start()
        process = server
        request(server, "initialize", buildJsonObject {
            put("processId", JsonNull)
            put("rootUri", JsonNull)
            putJsonObject("capabilities") {}
        })
        notify(server, "initialized", buildJsonObject {})
        notify(server, "textDocument/didOpen", buildJsonObject {
            putJsonObject("textDocument") {
                put("uri", URI)
                put("languageId", "wolfram")
                put("version", 0)
                put("text", "")
            }
        })
        return server
    }

    private fun stop() {
        process?.destroyForcibly()
        process = null
    }

    private fun request(server: Process, method: String, params: JsonObject): JsonElement {
        val id = ++lastId
        send(server, buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        })
        while (true) {
            val message = receive(server.inputStream)
            if (message["id"] == JsonPrimitive(id)) {
                return message["result"] ?: JsonNull
            }
        }
    }

    private fun notify(server: Process, method: String, params: JsonObject) = send(server, buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
    })

    private fun send(server: Process, message: JsonObject) {
        val body = message.toString().toByteArray()
        server.outputStream.write("Content-Length: ${body.size}\r\n\r\n".toByteArray() + body)
        server.outputStream.flush()
    }

    private fun receive(input: InputStream): JsonObject {
        var length = 0
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) throw EOFException("The Woxi language server has ended")
            read += count
        }
        return Json.parseToJsonElement(body.decodeToString()).jsonObject
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw EOFException("The Woxi language server has ended")
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
    }

    private companion object {
        const val URI = "file:///calc.wl"
        const val ATTEMPTS = 2
        const val TIMEOUT_MS = 3_000L
        val OPTIONS_BLOCK = Regex("""\*\*Options\*\*.*?```\w*\n(.*?)```""", RegexOption.DOT_MATCHES_ALL)
        val OPTION_LINE = Regex("""(\w+) (?:->|:>) (.+)""")

        fun parseHelp(result: JsonObject): WoxiFunctionHelp {
            val signatures = result.getValue("signatures").jsonArray.map { it.jsonObject }
            val documentation = (signatures.firstOrNull()?.get("documentation") as? JsonObject)
                ?.get("value")?.jsonPrimitive?.content.orEmpty()
            val options = OPTIONS_BLOCK.find(documentation)?.groupValues?.get(1).orEmpty().lines()
                .mapNotNull { line -> OPTION_LINE.matchEntire(line)?.destructured?.let { (name, value) -> WoxiOption(name, value) } }
            return WoxiFunctionHelp(
                forms = signatures.map { WoxiForm.parse(it.getValue("label").jsonPrimitive.content) }.distinct(),
                options = options,
            )
        }
    }
}
