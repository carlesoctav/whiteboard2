package com.whiteboard2.desktop.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.encoding.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TOKEN = "secret-token"

/** The `/mcp` endpoint with a few tools. It keeps the last call and answers it with [answer]. */
internal class FakeHub : AutoCloseable {
    var answer = """{"content":[{"type":"text","text":"done"}]}"""
    var lastTool: String? = null
    var lastArguments: JsonObject? = null
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/mcp", ::handle)
        start()
    }
    val env get() = mapOf("WB2_SERVER_URL" to "http://127.0.0.1:${server.address.port}", "WB2_MCP_TOKEN" to TOKEN)

    private fun handle(exchange: HttpExchange) = exchange.use {
        if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $TOKEN") {
            exchange.sendResponseHeaders(401, -1)
            return@use
        }
        val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
        val result = if (request["method"]!!.jsonPrimitive.content == "tools/list") {
            TOOLS
        } else {
            val params = request["params"]!!.jsonObject
            lastTool = params["name"]!!.jsonPrimitive.content
            lastArguments = params["arguments"]!!.jsonObject
            answer
        }
        val body = """{"jsonrpc":"2.0","id":1,"result":$result}""".encodeToByteArray()
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.write(body)
    }

    override fun close() = server.stop(0)

    private companion object {
        const val TOOLS = """{"tools":[
          {"name":"wb_context","description":"What is open.","inputSchema":{"type":"object","properties":{}}},
          {"name":"wb_quiz_context","description":"Read this before a quiz. Then ask.","inputSchema":{"type":"object","properties":{"notebook":{"type":"string","description":"Id or name"}}}},
          {"name":"wb_problem_unlock","description":"Unlock a solution.","inputSchema":{"type":"object","properties":{"problem":{"type":"string"},"force":{"type":"boolean"}},"required":["problem"]}},
          {"name":"wb_problem_add","description":"Add one problem to a notebook.","inputSchema":{"type":"object","properties":{
            "notebook":{"type":"string","description":"Id or name of the notebook"},"title":{"type":"string"},"body":{"type":"string"},"solution":{"type":"string"},
            "source_page":{"type":"integer"},"scale":{"type":"number"}},"required":["notebook","title","body","solution"]}},
          {"name":"wb_explanation_add","description":"Add an explanation to a notebook.","inputSchema":{"type":"object","properties":{
            "notebook":{"type":"string","description":"Id or name of the notebook"},"title":{"type":"string"},"body":{"type":"string"}},"required":["notebook","title","body"]}}
        ]}"""
    }
}

class HubCommandsTest {
    private val hub = FakeHub()

    @TempDir
    lateinit var dir: Path

    private class Result(val code: Int, val out: String, val err: String)

    private fun wb(vararg args: String, stdin: String = "", env: Map<String, String> = hub.env): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runHubCommand(args.toList(), env, dir, stdin.byteInputStream(), PrintStream(out), PrintStream(err))
        return Result(code, out.toString(), err.toString())
    }

    @AfterEach
    fun stop() = hub.close()

    @Test
    fun `a command calls its tool with typed arguments and texts from files`() {
        val body = dir.resolve("body.typ").also { Files.writeString(it, "Prove that \$x > 0\$.\n") }
        val result = wb(
            "problem", "add", "Analysis", "--title", "42", "--body", "@$body", "--solution", "-", "--source-page=17", "--scale", "1.5",
            stdin = "By \"definition\".",
        )
        assertEquals(0, result.code, result.err)
        assertEquals("done\n", result.out)
        assertEquals("wb_problem_add", hub.lastTool)
        assertEquals<JsonElement>(
            Json.parseToJsonElement(
                """{"notebook":"Analysis","title":"42","body":"Prove that ${'$'}x > 0${'$'}.\n","solution":"By \"definition\".","source_page":17,"scale":1.5}""",
            ),
            hub.lastArguments!!,
        )
        wb("problem", "unlock", "p1", "--force")
        assertEquals<JsonElement>(Json.parseToJsonElement("""{"problem":"p1","force":true}"""), hub.lastArguments!!)
        assertEquals(0, wb("quiz", "context").code)
        assertEquals("wb_quiz_context", hub.lastTool)
    }

    @Test
    fun `pictures are saved and their paths printed`() {
        val png = byteArrayOf(1, 2, 3)
        hub.answer = """{"content":[{"type":"text","text":"Page 1:"},{"type":"image","mimeType":"image/png","data":"${Base64.encode(png)}"}]}"""
        val folder = dir.resolve("shots").toString()
        val lines = wb("quiz", "context", "--out", folder).out.lines()
        assertEquals("Page 1:", lines[0])
        assertEquals(File(folder).absolutePath, File(lines[1]).parent)
        assertContentEquals(png, File(lines[1]).readBytes())
    }

    @Test
    fun `mistakes go to stderr with exit code 1 and call nothing`() {
        fun assertFails(result: Result, message: String) {
            assertEquals(1, result.code)
            assertEquals("", result.out)
            assertTrue(message in result.err, result.err)
        }
        assertFails(wb("problem", "ad"), "wb problem unlock")
        assertFails(wb("problem", "add", "Quiz", "--source_page", "two"), "whole number")
        assertFails(wb("problem", "add", "Quiz", "--colour", "red"), "has no --colour")
        assertFails(wb("problem", "add", "Quiz", "--notebook", "Other"), "given twice")
        assertFails(wb("problem", "add", "Quiz", "--body", "@${dir.resolve("no.typ")}"), "File not found")
        assertFails(wb("problem", "add", "Quiz", "--title"), "Missing value")
        assertEquals(null, hub.lastTool)

        hub.answer = """{"isError":true,"content":[{"type":"text","text":"Error: the solution is locked"}]}"""
        assertFails(wb("problem", "unlock", "p1"), "the solution is locked")
    }

    @Test
    fun `it explains missing settings and never prints the token`() {
        val missing = wb("quiz", "context", env = emptyMap())
        assertEquals(1, missing.code)
        assertTrue("WB2_SERVER_URL" in missing.err && "WB2_MCP_TOKEN" in missing.err)
        val refused = wb("quiz", "context", env = hub.env + ("WB2_MCP_TOKEN" to "wrong-token"))
        assertTrue("refused" in refused.err)
        assertFalse("wrong-token" in refused.err)
        assertTrue("http(s)" in wb("quiz", "context", env = hub.env + ("WB2_SERVER_URL" to "file:///etc/passwd")).err)
        hub.close()
        assertTrue("Can't reach" in wb("quiz", "context").err)
    }

    @Test
    fun `help lists the tools of the server, without those that are local here`() {
        val all = wb("help").out
        assertTrue("wb problem add" in all && "wb explanation add" in all && "wb quiz context     Read this before a quiz\n" in all, all)
        assertFalse(all.lines().any { it.trim().startsWith("wb context") }, all)
        val one = wb("help", "problem", "add").out
        assertTrue("wb problem add [notebook]" in one && "--source_page (integer, optional)" in one, one)
        assertEquals(one, wb("problem", "add", "--help").out)
    }

    @Test
    fun `explanation add without a picture prints text cleanly and does not create output dir`() {
        val body = dir.resolve("widget.typ").also {
            Files.writeString(
                it,
                """#html.elem("button", attrs: (id: "b"))[Go]""" + "\n" +
                    """#html.elem("script", "console.log(1)")""",
            )
        }
        hub.answer = """{"content":[{"type":"text","text":"{\"id\":\"exp-1\",\"status\":\"added\"}"}]}"""
        val unusedOut = dir.resolve("should-not-exist").toFile()
        val result = wb("explanation", "add", "Analysis", "--title", "Widget", "--body", "@$body", "--out", unusedOut.path)
        assertEquals(0, result.code, result.err)
        assertEquals("{\"id\":\"exp-1\",\"status\":\"added\"}\n", result.out)
        assertEquals("wb_explanation_add", hub.lastTool)
        assertFalse(unusedOut.exists(), "No image output dir should be created when no picture is returned")
    }

    @Test
    fun `bundled skill documents Typst HTML rendering and interactive explanations`() {
        val installed = installSkill(dir.toFile())
        val text = installed.readText()
        assertTrue("--features html" in text, "SKILL.md should document Typst --features html")
        assertTrue("#html.elem(\"script\"" in text, "SKILL.md should document #html.elem(\"script\", ...)")
        assertTrue("#html.frame" in text, "SKILL.md should document #html.frame(...)")
        for (cssVar in listOf("--bg", "--fg", "--surface", "--muted", "--accent", "--border")) {
            assertTrue(cssVar in text, "SKILL.md should document CSS variable $cssVar")
        }
    }
}
