package com.whiteboard2.server.mcp

import com.whiteboard2.synccore.SyncException
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

internal val READ_ONLY = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)
internal val ADDS = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false)
internal val CHANGES = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true)
internal val DELETES = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

internal class Params {
    val properties = LinkedHashMap<String, JsonObject>()
    val required = ArrayList<String>()

    fun add(name: String, type: String, description: String, required: Boolean = false, values: List<String> = emptyList()) {
        properties[name] = buildJsonObject {
            put("type", type)
            put("description", description)
            if (values.isNotEmpty()) put("enum", JsonArray(values.map(::JsonPrimitive)))
        }
        if (required) this.required += name
    }

    fun text(name: String, description: String, required: Boolean = false, values: List<String> = emptyList()) =
        add(name, "string", description, required, values)

    fun int(name: String, description: String) = add(name, "integer", description)
    fun number(name: String, description: String) = add(name, "number", description)
    fun bool(name: String, description: String) = add(name, "boolean", description)
}

internal fun params(block: Params.() -> Unit = {}): ToolSchema {
    val params = Params().apply(block)
    return ToolSchema(properties = JsonObject(params.properties), required = params.required)
}

/** What a tool can't do is a normal answer for the AI, not a broken server. */
internal suspend inline fun toolCall(block: () -> CallToolResult): CallToolResult =
    try {
        block()
    } catch (e: IllegalArgumentException) {
        failed(e.message)
    } catch (e: IllegalStateException) {
        failed(e.message)
    } catch (e: SyncException) {
        failed(e.detail ?: e.code)
    }

internal fun failed(message: String?) = CallToolResult(content = listOf(TextContent("Error: $message")), isError = true)

internal fun jsonText(block: JsonObjectBuilder.() -> Unit) = TextContent(buildJsonObject(block).toString())

internal fun result(vararg images: ByteArray?, block: JsonObjectBuilder.() -> Unit): CallToolResult =
    CallToolResult(content = listOf<ContentBlock>(jsonText(block)) + images.filterNotNull().map { image(it, "image/png") })

internal fun image(bytes: ByteArray, mimeType: String) = ImageContent(data = Base64.encode(bytes), mimeType = mimeType)

internal fun JsonObject?.optString(key: String): String? =
    this?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject?.reqString(key: String): String =
    optString(key) ?: throw IllegalArgumentException("Missing required parameter '$key'")

internal fun JsonObject?.optInt(key: String): Int? = this?.get(key)?.jsonPrimitive?.intOrNull

internal fun JsonObject?.optDouble(key: String): Double? = this?.get(key)?.jsonPrimitive?.doubleOrNull

internal fun JsonObject?.optBool(key: String): Boolean? = this?.get(key)?.jsonPrimitive?.booleanOrNull
