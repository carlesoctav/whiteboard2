package com.whiteboard2.desktop.sync

import com.whiteboard2.desktop.data.UnsupportedDatabaseException
import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.WHITEBOARD_PROTOCOL_VERSION
import org.java_websocket.client.WebSocketClient
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ServerHandshake
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSyncServerTest {
    private val databases = LinkedBlockingQueue<String>()
    private val messages = LinkedBlockingQueue<SyncMessage>()
    private val states = LinkedBlockingQueue<SyncConnectionState>()
    private val started = CountDownLatch(1)
    private val server = DesktopSyncServer(
        onDatabase = { _, _, bytes ->
            if (bytes.decodeToString() == "newer") throw UnsupportedDatabaseException("Update 2Sigma on this computer.")
            databases += bytes.decodeToString()
        },
        onSyncMessage = { messages += it },
        onState = {
            states += it
            started.countDown()
        },
        port = 0,
    )

    private inner class Tablet : WebSocketClient(URI("ws://127.0.0.1:${server.port}")) {
        val received = LinkedBlockingQueue<SyncMessage>()
        val closed = CompletableFuture<Pair<Int, String>>()
        override fun onOpen(handshake: ServerHandshake) = Unit
        override fun onMessage(message: String) {
            received += ProtocolJson.decodeFromString(SyncMessage.serializer(), message)
        }
        override fun onClose(code: Int, reason: String, remote: Boolean) {
            closed.complete(code to reason)
        }
        override fun onError(ex: Exception) = Unit
        fun hello(version: Int = WHITEBOARD_PROTOCOL_VERSION) = send(SyncMessage.Hello("tab", "Pad", version))
        fun send(msg: SyncMessage) = send(ProtocolJson.encodeToString(SyncMessage.serializer(), msg))
        fun next(): SyncMessage? = received.poll(5, TimeUnit.SECONDS)

        /** Everything sent before is handled once the pong is back. */
        fun flush() {
            send(SyncMessage.Ping(1))
            while (next() !is SyncMessage.Pong) assertTrue(isOpen)
        }
    }

    private fun tablet() = Tablet().apply { assertTrue(connectBlocking(5, TimeUnit.SECONDS)) }

    private fun lastState(): SyncConnectionState {
        var last = states.poll(5, TimeUnit.SECONDS)!!
        while (true) last = states.poll(300, TimeUnit.MILLISECONDS) ?: return last
    }

    @BeforeEach
    fun start() {
        server.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))
    }

    @AfterEach
    fun stop() = server.stop(500)

    @Test
    fun `a tablet with an older app gets a clear answer and changes nothing`() {
        val tablet = tablet()
        // As version 4 sends it: the database and changes right after the hello, with section ids.
        tablet.hello(version = 4)
        tablet.send("old database".encodeToByteArray())
        runCatching { tablet.send("""{"type":"select_section","notebook_id":"nb","section_id":"s"}""") }
        assertIs<SyncMessage.Hello>(tablet.next())
        val (code, reason) = tablet.closed.get(5, TimeUnit.SECONDS)
        assertEquals(CloseFrame.REFUSE, code)
        assertTrue("older version" in reason)
        assertTrue("older version" in assertIs<SyncConnectionState.Disconnected>(lastState()).error!!)
        assertNull(databases.poll())
        assertNull(messages.poll())
    }

    @Test
    fun `a tablet with a newer app is asked to wait for an update of this computer`() {
        val tablet = tablet()
        tablet.hello(version = WHITEBOARD_PROTOCOL_VERSION + 1)
        assertTrue("newer version" in tablet.closed.get(5, TimeUnit.SECONDS).second)
        assertNull(databases.poll())
    }

    @Test
    fun `changes count only after the database they are about`() {
        val tablet = tablet()
        val change = SyncMessage.SelectPage("note", 1)
        tablet.hello()
        tablet.send(change)
        tablet.flush()
        assertNull(messages.poll())

        tablet.send("good".encodeToByteArray())
        tablet.send(change)
        tablet.flush()
        assertEquals("good", databases.poll())
        assertEquals(change, messages.poll())
        server.sendToTablet(SyncMessage.SelectPage("note", 0))
        assertEquals(SyncMessage.SelectPage("note", 0), tablet.next())
        tablet.closeBlocking()
    }

    @Test
    fun `a refused database closes the connection with the reason`() {
        val tablet = tablet()
        tablet.hello()
        tablet.send("newer".encodeToByteArray())
        assertEquals(CloseFrame.REFUSE to "Update 2Sigma on this computer.", tablet.closed.get(5, TimeUnit.SECONDS))
        assertEquals("Update 2Sigma on this computer.", assertIs<SyncConnectionState.Disconnected>(lastState()).error)
    }

    @Test
    fun `sendToTablet works immediately inside onDatabase callback`() {
        val ready = CountDownLatch(1)
        lateinit var localServer: DesktopSyncServer
        localServer = DesktopSyncServer(
            onDatabase = { _, _, _ ->
                localServer.sendToTablet(SyncMessage.RequestSource("nb1", "sha-missing"))
            },
            onSyncMessage = {},
            onState = { ready.countDown() },
            port = 0,
        )
        localServer.start()
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val client = object : WebSocketClient(URI("ws://127.0.0.1:${localServer.port}")) {
                val received = LinkedBlockingQueue<SyncMessage>()
                override fun onOpen(handshake: ServerHandshake) = Unit
                override fun onMessage(message: String) {
                    received += ProtocolJson.decodeFromString(SyncMessage.serializer(), message)
                }
                override fun onClose(code: Int, reason: String, remote: Boolean) = Unit
                override fun onError(ex: Exception) = Unit
            }
            assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
            client.send(ProtocolJson.encodeToString(SyncMessage.serializer(), SyncMessage.Hello("tab", "Pad", WHITEBOARD_PROTOCOL_VERSION)))
            assertIs<SyncMessage.Hello>(client.received.poll(5, TimeUnit.SECONDS))
            client.send("ok".encodeToByteArray())
            assertEquals(SyncMessage.RequestSource("nb1", "sha-missing"), client.received.poll(5, TimeUnit.SECONDS))
            client.closeBlocking()
        } finally {
            localServer.stop(500)
        }
    }
}
