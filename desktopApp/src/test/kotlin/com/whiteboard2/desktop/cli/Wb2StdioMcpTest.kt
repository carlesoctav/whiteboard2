package com.whiteboard2.desktop.cli

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.sync.InternetSyncClient
import com.whiteboard2.desktop.sync.InternetSyncConfig
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.InternetSyncJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wb2StdioMcpTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun seedWorkspace(rootDir: Path) {
        val store = DesktopWhiteboardStore(rootDir)
        try {
            val manifest = store.local.manifest()
            val secId = manifest.activeSectionId
            val pageId = store.local.pageId(secId, 0)
            store.local.insertStrokes(
                secId,
                pageId,
                listOf(
                    WbStroke(
                        id = "stroke-1",
                        color = "#ECEEF2",
                        size = 4f,
                        tool = WbTool.PEN,
                        points = listOf(WbPoint(100f, 100f, 0.5f, 0L), WbPoint(220f, 180f, 0.5f, 16L)),
                    ),
                ),
            )
        } finally {
            store.device?.close()
            store.local.close()
        }
    }

    private fun runStdioExchange(
        rootDir: Path,
        beforeReadSync: (suspend () -> String?)? = null,
        block: (send: (String) -> Unit, readJson: () -> JsonObject) -> Unit,
    ) = runBlocking {
        val clientToServerOut = PipedOutputStream()
        val clientToServerIn = PipedInputStream(clientToServerOut, 65536)
        val serverToClientOut = PipedOutputStream()
        val serverToClientIn = PipedInputStream(serverToClientOut, 65536)

        val serverJob = async(Dispatchers.IO) {
            serveStdioMcp(
                input = clientToServerIn,
                output = serverToClientOut,
                rootDir = rootDir,
                beforeReadSync = beforeReadSync,
            )
        }

        val reader = BufferedReader(InputStreamReader(serverToClientIn, StandardCharsets.UTF_8))
        val send: (String) -> Unit = { line ->
            clientToServerOut.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
            clientToServerOut.flush()
        }
        val readJson: () -> JsonObject = {
            val line = reader.readLine() ?: error("Unexpected EOF from MCP stdio server")
            json.parseToJsonElement(line).jsonObject
        }

        try {
            withTimeout(15_000L) {
                block(send, readJson)
            }
        } finally {
            runCatching { clientToServerOut.close() }
            withTimeout(5_000L) { serverJob.await() }
            runCatching { reader.close() }
            runCatching { serverToClientOut.close() }
        }
    }

    private fun initializeSession(send: (String) -> Unit, readJson: () -> JsonObject) {
        send(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test-client","version":"1.0"}}}""",
        )
        val initResp = readJson()
        assertEquals(1, initResp["id"]?.jsonPrimitive?.content?.toInt())
        assertNotNull(initResp["result"]?.jsonObject?.get("serverInfo"))
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
    }

    @Test
    fun `stdio initialize and tools list expose exact 9 Notebook and Source tools without search`(@TempDir rootDir: Path) {
        seedWorkspace(rootDir)

        runStdioExchange(rootDir) { send, readJson ->
            initializeSession(send, readJson)

            send("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            val listResp = readJson()
            val tools = listResp["result"]!!.jsonObject["tools"]!!.jsonArray
            val toolNames = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()

            val expected = setOf(
                "wb_context",
                "wb_list_notebooks",
                "wb_get_notebook",
                "wb_create_notebook",
                "wb_render_page",
                "wb_list_sources",
                "wb_get_source",
                "wb_read_source_pages",
                "wb_add_source",
            )
            assertEquals(expected, toolNames)
            assertFalse("wb_search_source" in toolNames)
            assertFalse("wb_search_pdf" in toolNames)

            val addSourceProps = tools
                .first { it.jsonObject["name"]!!.jsonPrimitive.content == "wb_add_source" }
                .jsonObject["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
            assertTrue("local_path" in addSourceProps, "stdio wb_add_source must support local_path")
            assertTrue("url" in addSourceProps, "stdio wb_add_source must support url")
        }
    }

    @Test
    fun `read tools succeed with sync_warning and return local mirror when incremental sync fails`(@TempDir rootDir: Path) {
        // Reserve a closed local port so HTTP connection fails fast (offline/unreachable server)
        val closedPort = ServerSocket(0).use { it.localPort }
        val vaultId = "vault-offline-test"

        // Seed a local synced mirror database for the paired vault
        val store = DesktopWhiteboardStore(rootDir)
        try {
            val mirror = store.ensureMirrorDatabase(vaultId, "Offline Tablet")
            mirror.seedIfEmpty()
        } finally {
            store.device?.close()
            store.local.close()
        }

        // Write paired internet-sync.json pointing to the unreachable port
        val cfg = InternetSyncConfig(
            serverOrigin = "http://127.0.0.1:$closedPort",
            vaultId = vaultId,
            deviceId = "dev-desktop-test",
            deviceToken = "tok-test",
            deviceName = "Test Desktop",
            role = DeviceRole.READER,
            writerEpoch = 1L,
            lastSeq = 7L,
            lastSourceSeq = 2L,
            writerDeviceId = "dev-tablet-1",
            writerDeviceName = "Offline Tablet",
        )
        Files.writeString(
            rootDir.resolve(InternetSyncClient.CONFIG_FILE_NAME),
            InternetSyncJson.encodeToString(InternetSyncConfig.serializer(), cfg),
            StandardCharsets.UTF_8,
        )

        // Uses real default beforeReadSync (no stub!) so it actually tries pullOnce against closedPort
        runStdioExchange(rootDir) { send, readJson ->
            initializeSession(send, readJson)

            send("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wb_list_notebooks","arguments":{}}}""")
            val resp = readJson()
            val result = resp["result"]!!.jsonObject
            assertFalse(result["isError"]?.jsonPrimitive?.booleanOrNull == true, "Tool call must not fail when sync fails")

            val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
            val payload = json.parseToJsonElement(text).jsonObject
            val warning = payload["sync_warning"]?.jsonPrimitive?.contentOrNull
            assertNotNull(warning, "sync_warning must be present when incremental sync fails")
            assertTrue(warning.contains("Incremental sync failed"), "Unexpected warning: $warning")

            val notebooks = payload["notebooks"]!!.jsonArray
            assertEquals(1, notebooks.size, "Local synced mirror notebook must still be returned")
            assertEquals(DEFAULT_NOTEBOOK_NAME, notebooks.first().jsonObject["name"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `wb_render_page returns inline image and writes local file_path`(@TempDir rootDir: Path) {
        seedWorkspace(rootDir)

        runStdioExchange(rootDir) { send, readJson ->
            initializeSession(send, readJson)

            send("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"wb_render_page","arguments":{"format":"png"}}}""")
            val resp = readJson()
            val result = resp["result"]!!.jsonObject
            assertFalse(result["isError"]?.jsonPrimitive?.booleanOrNull == true)

            val content = result["content"]!!.jsonArray
            assertEquals(2, content.size, "Expected metadata TextContent + inline ImageContent")
            assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("image", content[1].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("image/png", content[1].jsonObject["mimeType"]!!.jsonPrimitive.content)
            assertTrue(content[1].jsonObject["data"]!!.jsonPrimitive.content.isNotBlank())

            val meta = json.parseToJsonElement(content[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
            val filePath = meta["pages"]!!.jsonArray.first().jsonObject["file_path"]!!.jsonPrimitive.content
            val renderedFile = File(filePath)
            assertTrue(renderedFile.isFile && renderedFile.length() > 100L, "Rendered PNG must exist at $filePath")
        }
    }

    @Test
    fun `unpair removes internet-sync config while preserving local databases`(@TempDir rootDir: Path) {
        seedWorkspace(rootDir)
        val cfgPath = rootDir.resolve(InternetSyncClient.CONFIG_FILE_NAME)
        val cfg = InternetSyncConfig(
            serverOrigin = "http://127.0.0.1:8080",
            vaultId = "vault-reset",
            deviceId = "dev-1",
            deviceToken = "tok-1",
            deviceName = "Desktop",
            role = DeviceRole.READER,
        )
        Files.writeString(cfgPath, InternetSyncJson.encodeToString(InternetSyncConfig.serializer(), cfg))

        InternetSyncClient(rootDir = rootDir).use { it.unpair() }

        assertNull(InternetSyncClient.loadConfig(rootDir))
        assertFalse(Files.exists(cfgPath))
        assertTrue(Files.exists(rootDir.resolve("local.db")))
    }
}
