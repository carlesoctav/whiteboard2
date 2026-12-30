package com.whiteboard2.desktop.cli

import com.whiteboard2.desktop.sync.InternetSyncClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration

private const val ENV_URL = "WB2_SERVER_URL"
private const val ENV_TOKEN = "WB2_MCP_TOKEN"

internal class CliException(message: String) : RuntimeException(message)

internal fun fail(message: String): Nothing = throw CliException(message)

/** Calls the tools of the server's stateless `/mcp` endpoint, which needs no initialize step. */
internal class HubClient(private val endpoint: URI, private val token: String) {
    // Never follows redirects, so the token only goes to the configured address.
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun listTools(): List<JsonObject> =
        request("tools/list", JsonObject(emptyMap()), Duration.ofSeconds(15))["tools"]?.jsonArray?.map { it.jsonObject }
            ?: fail("$endpoint sent no list of tools")

    /** The answer of the tool, which can be an error with `isError`. */
    fun callTool(name: String, arguments: JsonObject): JsonObject = request(
        "tools/call",
        buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        },
        Duration.ofSeconds(120),
    )

    private fun request(method: String, params: JsonObject, timeout: Duration): JsonObject {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", method)
            put("params", params)
        }.toString()
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: IOException) {
            fail("Can't reach the 2Sigma server at $endpoint: ${e.message ?: e.javaClass.simpleName}")
        }
        when (response.statusCode()) {
            in 200..299 -> Unit
            401, 403 -> fail("$endpoint refused $ENV_TOKEN. Check that it is the server's current MCP token.")
            else -> fail("$endpoint answered HTTP ${response.statusCode()}: ${response.body().take(300)}")
        }
        val reply = try {
            Json.parseToJsonElement(response.body()).jsonObject
        } catch (_: IllegalArgumentException) {
            fail("$endpoint didn't answer like a 2Sigma server")
        }
        reply["error"]?.let { error ->
            fail("Server error: ${(error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: error}")
        }
        return reply["result"] as? JsonObject ?: fail("$endpoint sent an empty answer")
    }

    companion object {
        /** False when nobody gave the CLI a token, so there is no reason to complain about it. */
        fun hasToken(env: Map<String, String>): Boolean = !env[ENV_TOKEN].isNullOrBlank()

        fun fromSettings(env: Map<String, String>, rootDir: Path): HubClient {
            val url = env[ENV_URL]?.takeIf { it.isNotBlank() } ?: InternetSyncClient.loadConfig(rootDir)?.serverOrigin
            val token = env[ENV_TOKEN]?.trim()?.takeIf { it.isNotEmpty() }
            if (url == null || token == null) {
                fail(
                    buildString {
                        append("This command needs the 2Sigma server. Missing:")
                        if (url == null) append("\n  $ENV_URL    server address, such as https://wb.example.com (or pair with 'wb sync join')")
                        if (token == null) {
                            append("\n  $ENV_TOKEN     access token of the server's /mcp endpoint: the value of WB2_MCP_PAT on the server.")
                            append("\n                    The pairing made by 'wb sync join' isn't accepted there.")
                        }
                    },
                )
            }
            val uri = runCatching { URI(url.trim().trimEnd('/').removeSuffix("/mcp") + "/mcp") }.getOrNull()
            if (uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                fail("$ENV_URL isn't a valid http(s) address: $url")
            }
            if (token.any { it <= ' ' || it > '~' }) fail("$ENV_TOKEN has characters that a token can't have")
            return HubClient(uri, token)
        }
    }
}
