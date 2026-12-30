package com.whiteboard2.app.sync

import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.WHITEBOARD_PROTOCOL_VERSION
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AndroidSyncClientTest {

    @Test
    fun refusesOlderDesktopProtocolWithoutSendingDatabase() = runBlocking {
        val dbCalls = AtomicInteger(0)
        val receivedBinary = CopyOnWriteArrayList<ByteArray>()
        val server = FakeWsServer { ws ->
            val first = ws.readFrame()
            assertEquals(1, first.opcode)
            val hello = ProtocolJson.decodeFromString(SyncMessage.serializer(), first.payload.decodeToString()) as SyncMessage.Hello
            assertEquals(WHITEBOARD_PROTOCOL_VERSION, hello.protocolVersion)
            ws.sendText(
                ProtocolJson.encodeToString(
                    SyncMessage.serializer(),
                    SyncMessage.Hello(deviceName = "Old Desktop", protocolVersion = WHITEBOARD_PROTOCOL_VERSION - 1),
                ),
            )
            // Wait for client close; make sure no binary frame arrives.
            while (true) {
                val frame = ws.readFrameOrNull() ?: break
                if (frame.opcode == 2) receivedBinary += frame.payload
                if (frame.opcode == 8) break
            }
        }
        val client = AndroidSyncClient(
            prefs = InMemorySharedPreferences(),
            deviceName = "Tablet",
            dbBytesProvider = {
                dbCalls.incrementAndGet()
                "SQLITE".encodeToByteArray()
            },
        )
        try {
            client.connect(server.url)
            val disconnected = withTimeout(5_000) {
                client.connectionState.first { it is SyncConnectionState.Disconnected && it.error != null }
            } as SyncConnectionState.Disconnected
            assertTrue(disconnected.error!!.contains("Old Desktop"))
            assertTrue(disconnected.error!!.contains("older"))
            assertEquals(0, dbCalls.get())
            assertTrue(receivedBinary.isEmpty())
            assertEquals(1, server.connectionCount.get())
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun refusesNewerDesktopProtocolWithoutSendingDatabase() = runBlocking {
        val dbCalls = AtomicInteger(0)
        val server = FakeWsServer { ws ->
            ws.readFrame() // client Hello
            ws.sendText(
                ProtocolJson.encodeToString(
                    SyncMessage.serializer(),
                    SyncMessage.Hello(deviceName = "Future Desktop", protocolVersion = WHITEBOARD_PROTOCOL_VERSION + 1),
                ),
            )
            ws.readFrameOrNull()
        }
        val client = AndroidSyncClient(
            prefs = InMemorySharedPreferences(),
            deviceName = "Tablet",
            dbBytesProvider = {
                dbCalls.incrementAndGet()
                "SQLITE".encodeToByteArray()
            },
        )
        try {
            client.connect(server.url)
            val disconnected = withTimeout(5_000) {
                client.connectionState.first { it is SyncConnectionState.Disconnected && it.error != null }
            } as SyncConnectionState.Disconnected
            assertTrue(disconnected.error!!.contains("Future Desktop"))
            assertTrue(disconnected.error!!.contains("newer"))
            assertEquals(0, dbCalls.get())
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun sendsDatabaseOnlyAfterMatchingV5HelloAndSurfacesCloseReason() = runBlocking {
        val expectedDb = "v5-db-bytes".encodeToByteArray()
        val receivedDb = CompletableDeferred<ByteArray>()
        val allowClose = CompletableDeferred<Unit>()
        val server = FakeWsServer { ws ->
            val first = ws.readFrame()
            assertEquals("first frame must be Hello text", 1, first.opcode)
            ws.sendText(
                ProtocolJson.encodeToString(
                    SyncMessage.serializer(),
                    SyncMessage.Hello(deviceName = "My Desktop", protocolVersion = WHITEBOARD_PROTOCOL_VERSION),
                ),
            )
            val second = ws.readFrame()
            assertEquals("second frame must be binary DB after Hello", 2, second.opcode)
            receivedDb.complete(second.payload)
            runBlocking { allowClose.await() }
            ws.sendClose(1003, "Database rejected by desktop")
        }
        val client = AndroidSyncClient(
            prefs = InMemorySharedPreferences(),
            deviceName = "Tablet",
            dbBytesProvider = { expectedDb },
        )
        try {
            val connectedEvent = CompletableDeferred<Unit>()
            val collector = launch {
                client.connectedEvents.first()
                connectedEvent.complete(Unit)
            }
            client.connect(server.url)
            val connected = withTimeout(5_000) {
                client.connectionState.first { it is SyncConnectionState.Connected }
            } as SyncConnectionState.Connected
            assertEquals("My Desktop", connected.peerName)
            assertArrayEquals(expectedDb, withTimeout(5_000) { receivedDb.await() })
            withTimeout(5_000) { connectedEvent.await() }
            collector.cancel()

            // Desktop now refuses with close code 1003 + reason; reason must surface without reconnecting.
            allowClose.complete(Unit)
            val disconnected = withTimeout(5_000) {
                client.connectionState.first { it is SyncConnectionState.Disconnected }
            } as SyncConnectionState.Disconnected
            assertEquals("Database rejected by desktop", disconnected.error)
        } finally {
            client.close()
            server.close()
        }
    }
}

private class WsFrame(val opcode: Int, val payload: ByteArray)

/** Minimal RFC 6455 WebSocket server for JVM unit tests (no extra test dependencies). */
private class FakeWsServer(private val handler: (WsConn) -> Unit) {
    private val serverSocket = ServerSocket(0)
    val connectionCount = AtomicInteger(0)
    val url: String get() = "ws://127.0.0.1:${serverSocket.localPort}"

    private val thread = Thread {
        while (!serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            connectionCount.incrementAndGet()
            Thread {
                socket.use { s ->
                    runCatching {
                        val conn = upgrade(s) ?: return@runCatching
                        handler(conn)
                    }
                }
            }.apply { isDaemon = true; start() }
        }
    }.apply { isDaemon = true; start() }

    fun close() {
        runCatching { serverSocket.close() }
        thread.join(1_000)
    }

    private fun upgrade(socket: Socket): WsConn? {
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val headers = readHttpHeaders(input)
        val key = headers.entries.firstOrNull { it.key.equals("Sec-WebSocket-Key", ignoreCase = true) }?.value ?: return null
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
        )
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray())
        output.flush()
        return WsConn(input, output)
    }

    private fun readHttpHeaders(input: InputStream): Map<String, String> {
        val lines = mutableListOf<String>()
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (prev == '\r'.code && b == '\n'.code) {
                val line = buf.toString(Charsets.UTF_8.name()).removeSuffix("\r")
                buf.reset()
                if (line.isEmpty()) break
                lines += line
            } else {
                buf.write(b)
            }
            prev = b
        }
        return lines.drop(1).mapNotNull { line ->
            val idx = line.indexOf(':')
            if (idx < 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()
    }
}

private class WsConn(private val input: InputStream, private val output: OutputStream) {
    fun readFrame(): WsFrame = readFrameOrNull() ?: error("EOF")

    fun readFrameOrNull(): WsFrame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((input.read() shl 8) or input.read()).toLong()
        } else if (len == 127L) {
            val ext = ByteArray(8)
            readFully(ext)
            len = ByteBuffer.wrap(ext).long
        }
        val mask = if (masked) ByteArray(4).also(::readFully) else null
        val payload = ByteArray(len.toInt())
        readFully(payload)
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return WsFrame(opcode, payload)
    }

    fun sendText(text: String) = sendFrame(1, text.encodeToByteArray())

    fun sendClose(code: Int, reason: String) {
        val reasonBytes = reason.encodeToByteArray()
        val payload = ByteBuffer.allocate(2 + reasonBytes.size).putShort(code.toShort()).put(reasonBytes).array()
        sendFrame(8, payload)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        output.write(0x80 or opcode)
        when {
            payload.size < 126 -> output.write(payload.size)
            payload.size <= 0xFFFF -> {
                output.write(126)
                output.write((payload.size shr 8) and 0xFF)
                output.write(payload.size and 0xFF)
            }
            else -> error("payload too large")
        }
        output.write(payload)
        output.flush()
    }

    private fun readFully(buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) error("Unexpected EOF")
            off += n
        }
    }
}
