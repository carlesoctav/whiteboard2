package com.whiteboard2.app.notebooklm

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class NotebookLmClientTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun createAndListNotebooksSendExpectedHeadersAndBody() {
        var createAuth: String? = null
        var createProject: String? = null
        var createBody = ""
        server.createContext("/v1/notebooks") { exchange ->
            val method = exchange.requestMethod
            if (method == "POST") {
                createAuth = exchange.requestHeaders.getFirst("Authorization")
                createProject = exchange.requestHeaders.getFirst("x-goog-user-project")
                createBody = exchange.requestBody.readBytes().decodeToString()
                val resp = """{"name":"notebooks/abc-123","displayName":"Linear Algebra"}""".encodeToByteArray()
                exchange.sendResponseHeaders(200, resp.size.toLong())
                exchange.responseBody.use { it.write(resp) }
            } else {
                val resp = """{"notebooks":[{"name":"notebooks/abc-123","displayName":"Linear Algebra"}]}""".encodeToByteArray()
                exchange.sendResponseHeaders(200, resp.size.toLong())
                exchange.responseBody.use { it.write(resp) }
            }
        }

        val client = NotebookLmClient(apiOrigin = baseUrl)
        val created = client.createNotebook("tok-1", "test-gcp-project", "Linear Algebra")
        assertEquals("notebooks/abc-123", created.name)
        assertEquals("Bearer tok-1", createAuth)
        assertEquals("test-gcp-project", createProject)
        assertTrue(createBody.contains("Linear Algebra"))

        val list = client.listNotebooks("tok-1", "test-gcp-project")
        assertEquals(1, list.size)
        assertEquals("notebooks/abc-123", list.first().name)
    }

    @Test
    fun uploadSourceStreamsInChunksWithoutAuthorizationAndPollsUntilActive(): Unit = runBlocking {
        val uploadedChunks = mutableListOf<Triple<String?, String?, Int>>()
        val reassembled = ByteArrayOutputStream()
        var startProtocol: String? = null
        var startCommand: String? = null
        var startAuth: String? = null
        var startLength: String? = null
        val pollCount = AtomicInteger(0)

        server.createContext("/upload/v1/notebooks/nb-1/sources:upload") { exchange ->
            startProtocol = exchange.requestHeaders.getFirst("X-Goog-Upload-Protocol")
            startCommand = exchange.requestHeaders.getFirst("X-Goog-Upload-Command")
            startAuth = exchange.requestHeaders.getFirst("Authorization")
            startLength = exchange.requestHeaders.getFirst("X-Goog-Upload-Header-Content-Length")
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("X-Goog-Upload-URL", "$baseUrl/resumable/session-42")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }

        server.createContext("/resumable/session-42") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            assertNull("Authorization header MUST be omitted on resumable chunk POSTs", auth)
            val cmd = exchange.requestHeaders.getFirst("X-Goog-Upload-Command")
            val offset = exchange.requestHeaders.getFirst("X-Goog-Upload-Offset")
            val chunk = exchange.requestBody.readBytes()
            uploadedChunks.add(Triple(cmd, offset, chunk.size))
            reassembled.write(chunk)

            if (cmd == "upload, finalize") {
                val resp = """{"source":{"name":"notebooks/nb-1/sources/src-9","displayName":"paper.pdf","state":"PROCESSING"}}""".encodeToByteArray()
                exchange.sendResponseHeaders(200, resp.size.toLong())
                exchange.responseBody.use { it.write(resp) }
            } else {
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
        }

        server.createContext("/v1/notebooks/nb-1/sources/src-9") { exchange ->
            val attempt = pollCount.incrementAndGet()
            val state = if (attempt >= 2) "ACTIVE" else "PROCESSING"
            val resp = """{"name":"notebooks/nb-1/sources/src-9","displayName":"paper.pdf","state":"$state"}""".encodeToByteArray()
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }

        val tmpPdf = File.createTempFile("wb2-nlm-test-", ".pdf")
        try {
            val payload = ByteArray(25 * 1024) { idx -> (idx % 251).toByte() }
            tmpPdf.writeBytes(payload)

            val client = NotebookLmClient(
                apiOrigin = baseUrl,
                chunkSizeBytes = 10 * 1024,
                pollInitialDelayMs = 10L,
                pollMaxDelayMs = 20L,
                pollTimeoutMs = 5_000L,
            )
            val result = client.uploadSource(
                accessToken = "tok-secret",
                projectId = "test-gcp-project",
                notebookName = "notebooks/nb-1",
                pdfFile = tmpPdf,
                displayName = "paper.pdf",
            )

            assertEquals("resumable", startProtocol)
            assertEquals("start", startCommand)
            assertEquals("Bearer tok-secret", startAuth)
            assertEquals(payload.size.toString(), startLength)

            assertEquals(3, uploadedChunks.size)
            assertEquals(Triple("upload", "0", 10 * 1024), uploadedChunks[0])
            assertEquals(Triple("upload", (10 * 1024).toString(), 10 * 1024), uploadedChunks[1])
            assertEquals(Triple("upload, finalize", (20 * 1024).toString(), 5 * 1024), uploadedChunks[2])
            assertArrayEquals(payload, reassembled.toByteArray())

            assertEquals("notebooks/nb-1/sources/src-9", result.name)
            assertEquals("ACTIVE", result.state)
            assertEquals(2, pollCount.get())
        } finally {
            tmpPdf.delete()
        }
    }

    @Test(expected = IOException::class)
    fun uploadSourceFailsFastOnFailedState(): Unit = runBlocking {
        server.createContext("/upload/v1/notebooks/nb-1/sources:upload") { exchange ->
            exchange.requestBody.readBytes()
            exchange.responseHeaders.add("X-Goog-Upload-URL", "$baseUrl/resumable/fail-1")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/resumable/fail-1") { exchange ->
            exchange.requestBody.readBytes()
            val resp = """{"name":"notebooks/nb-1/sources/src-bad","state":"FAILED"}""".encodeToByteArray()
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }

        val tmpPdf = File.createTempFile("wb2-nlm-fail-", ".pdf")
        try {
            tmpPdf.writeBytes("%PDF-1.7\nhello".encodeToByteArray())
            val client = NotebookLmClient(apiOrigin = baseUrl, chunkSizeBytes = 1024)
            client.uploadSource("tok", "proj", "notebooks/nb-1", tmpPdf, "bad.pdf")
            Unit
        } finally {
            tmpPdf.delete()
        }
    }
}
