package com.whiteboard2.app.agent

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Something the agent can do. All [parameters] are required texts; the values describe them. */
internal class AgentTool(
    val name: String,
    val description: String,
    val parameters: Map<String, String> = emptyMap(),
    val run: suspend (arguments: Map<String, String>) -> String,
)

/** The message goes to the agent, so that it can correct its call. */
internal class ToolException(message: String) : Exception(message)

/** Answers MCP messages with [tools]. This is everything the agent can reach of the app. */
internal class McpTools(private val tools: List<AgentTool>) {
    /** For the agent's instructions, because agy does not show it the tools of an MCP server by itself. */
    fun describe(): String = tools.joinToString("\n") { tool ->
        val arguments = tool.parameters.entries.joinToString(", ") { (name, about) -> "\"$name\": $about" }
        "- ${tool.name} {$arguments}: ${tool.description}"
    }

    suspend fun answer(message: String): String? {
        val request = runCatching { Json.parseToJsonElement(message).jsonObject }.getOrNull()
            ?: return reply(JsonNull) { putError(-32700, "Not a JSON-RPC message") }
        val id = request["id"] ?: return null
        val params = request["params"] as? JsonObject
        return when (val method = request.text("method")) {
            "initialize" -> result(id) {
                put("protocolVersion", params?.text("protocolVersion") ?: "2025-06-18")
                putJsonObject("capabilities") { putJsonObject("tools") {} }
                putJsonObject("serverInfo") { put("name", "whiteboard"); put("version", "1") }
            }
            "ping" -> result(id) {}
            "tools/list" -> result(id) { putJsonArray("tools") { tools.forEach { add(it.schema()) } } }
            "tools/call" -> call(id, params)
            else -> reply(id) { putError(-32601, "Unknown method $method") }
        }
    }

    private suspend fun call(id: JsonElement, params: JsonObject?): String {
        val name = params?.text("name")
        var isError = false
        val text = try {
            val tool = tools.find { it.name == name }
                ?: throw ToolException("There is no tool $name. The tools are: ${tools.joinToString { it.name }}")
            val given = params?.get("arguments") as? JsonObject
            tool.run(
                tool.parameters.keys.associateWith { given?.text(it) ?: throw ToolException("The argument $it is missing") },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolException) {
            isError = true
            e.message.orEmpty()
        }
        return result(id) {
            putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
            put("isError", isError)
        }
    }

    private fun AgentTool.schema() = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {
                for ((parameter, about) in parameters) {
                    putJsonObject(parameter) { put("type", "string"); put("description", about) }
                }
            }
            putJsonArray("required") { parameters.keys.forEach { add(it) } }
        }
    }

    private fun result(id: JsonElement, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        reply(id) { putJsonObject("result", build) }

    private fun reply(id: JsonElement, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            build()
        }.toString()

    private fun kotlinx.serialization.json.JsonObjectBuilder.putError(code: Int, message: String) {
        putJsonObject("error") { put("code", code); put("message", message) }
    }
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
