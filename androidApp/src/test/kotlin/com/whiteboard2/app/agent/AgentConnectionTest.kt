package com.whiteboard2.app.agent

import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentConnectionTest {
    private val echo = AgentTool("echo", "Repeats a text.", mapOf("text" to "any text")) { it.getValue("text") }

    @Test
    fun mcpServerAnswersOnlyWithTheSecret() {
        val tools = McpTools(listOf(echo))
        McpHttpServer { runBlocking { tools.answer(it) } }.use { server ->
            fun post(body: String, authorization: String?): Pair<Int, String> {
                val connection = URI(server.url).toURL().openConnection() as HttpURLConnection
                connection.doOutput = true
                authorization?.let { connection.setRequestProperty("Authorization", it) }
                connection.outputStream.use { it.write(body.toByteArray()) }
                val code = connection.responseCode
                return code to if (code == 200) connection.inputStream.bufferedReader().readText() else ""
            }
            fun call(tool: String, arguments: String) = post(
                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""",
                server.authorization,
            )
            assertEquals(401, post("{}", null).first)
            assertEquals(401, post("{}", "Bearer wrong").first)
            assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", server.authorization).first)
            assertEquals(
                200 to """{"jsonrpc":"2.0","id":7,"result":{"content":[{"type":"text","text":"∫ hi"}],"isError":false}}""",
                call("echo", """{"text":"∫ hi"}"""),
            )
            assertTrue(call("read_file", "{}").second.contains("There is no tool read_file"))
            assertTrue(call("echo", "{}").second.contains("The argument text is missing"))
        }
    }

    @Test
    fun proxyRefusesOtherAppsAndOtherHosts() {
        ConnectProxy().use { proxy ->
            val url = URI(proxy.url)
            val secret = java.util.Base64.getEncoder().encodeToString(url.userInfo.toByteArray())
            fun connect(target: String, authorization: String): String = Socket("127.0.0.1", url.port).use { socket ->
                socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nProxy-Authorization: $authorization\r\n\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readLine().split(' ')[1]
            }
            assertEquals("407", connect("play.googleapis.com:443", "Basic wrong"))
            for (target in listOf("example.com:443", "evilgoogleapis.com:443", "play.googleapis.com:80", "127.0.0.1:443")) {
                assertEquals(target, "403", connect(target, "Basic $secret"))
            }
        }
    }

    @Test
    fun acpAnswersPermissionsAndReportsTheEnd() = runBlocking {
        val fromAgent = PipedOutputStream()
        val toAgent = PipedInputStream()
        val updates = LinkedBlockingQueue<JsonObject>()
        val acp = AcpConnection(
            PipedInputStream(fromAgent), PipedOutputStream(toAgent), updates::add, { it == "MCP Tool echo" }, {},
        )
        val answers = LinkedBlockingQueue<String>()
        thread(isDaemon = true) {
            fun say(line: String) { fromAgent.write("$line\n".toByteArray()); fromAgent.flush() }
            fun ask(title: String) = say(
                """{"jsonrpc":"2.0","id":"p","method":"session/request_permission","params":{"toolCall":{"title":"$title"},""" +
                    """"options":[{"optionId":"yes","kind":"allow_once"},{"optionId":"no","kind":"reject_once"}]}}""",
            )
            val lines = toAgent.bufferedReader()
            lines.readLine()
            say("a log line")
            ask("MCP Tool echo")
            answers += lines.readLine()
            ask("touch pwned.txt")
            answers += lines.readLine()
            say("""{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"x"}}}""")
            say("""{"jsonrpc":"2.0","id":1,"result":{"ok":"1"}}""")
            lines.readLine()
            fromAgent.close()
        }
        withTimeout(10_000) {
            assertEquals("1", acp.request("first", buildJsonObject {}).text("ok"))
            assertTrue(answers.take().contains("\"optionId\":\"yes\""))
            assertTrue(answers.take().contains("\"optionId\":\"no\""))
            assertEquals("x", updates.take().text("sessionUpdate"))
            try {
                acp.request("second", buildJsonObject {})
                fail("The agent has ended")
            } catch (_: IOException) {
            }
        }
    }

    @Test
    fun unpacksOnlyACompleteProgram() {
        val header = ByteArray(512).also { "00000000005\u0000".toByteArray().copyInto(it, 124) }
        val target = File.createTempFile("agy", null).apply { deleteOnExit() }
        unpackProgram((header + "hello".toByteArray() + ByteArray(507)).inputStream(), target) {}
        assertEquals("hello", target.readText())
        assertTrue(runCatching { unpackProgram((header + "hel".toByteArray()).inputStream(), target) {} }.isFailure)
        assertFalse(runCatching { unpackProgram((header + "hello".toByteArray()).inputStream(), target) {} }.isFailure)
    }
}
