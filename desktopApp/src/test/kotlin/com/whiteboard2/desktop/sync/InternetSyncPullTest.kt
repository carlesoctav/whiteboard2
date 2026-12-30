package com.whiteboard2.desktop.sync

import com.sun.net.httpserver.HttpServer
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.hubChange
import com.whiteboard2.desktop.data.problemOp
import com.whiteboard2.desktop.data.stroke
import com.whiteboard2.desktop.data.writeVersion1
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourcePullResponse
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.TailPullResponse
import com.whiteboard2.sync.wire.VaultOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

class InternetSyncPullTest {
    private var tail = emptyList<VaultOpEnvelope>()
    private var hubOps = emptyList<SourceOpEnvelope>()
    private var epoch = 1L
    private var snapshot: ByteArray? = null

    private fun after(query: String) = Regex("after=(\\d+)").find(query)!!.groupValues[1].toLong()

    private val hub = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        fun json(path: String, answer: (query: String) -> String) = createContext(path) { exchange ->
            val body = answer(exchange.requestURI.query.orEmpty()).encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        json(SyncPaths.TAIL) { query ->
            val ops = tail.filter { it.seq > after(query) }
            InternetSyncJson.encodeToString(TailPullResponse.serializer(), TailPullResponse(epoch, tail.size.toLong(), hubOps.size.toLong(), "tab", ops))
        }
        json(SyncPaths.SOURCES_PULL) { query ->
            val ops = hubOps.filter { it.sourceSeq > after(query) }
            InternetSyncJson.encodeToString(SourcePullResponse.serializer(), SourcePullResponse(hubOps.size.toLong(), ops))
        }
        createContext(SyncPaths.BOOTSTRAP_LATEST) { exchange ->
            exchange.responseHeaders.add("X-Writer-Epoch", "$epoch")
            exchange.responseHeaders.add("X-Sync-Seq", "0")
            exchange.responseHeaders.add("X-Source-Seq", "0")
            exchange.sendResponseHeaders(200, snapshot!!.size.toLong())
            exchange.responseBody.use { it.write(snapshot!!) }
        }
        start()
    }

    @AfterEach
    fun stop() = hub.stop(0)

    private fun op(seq: Long, payload: String) = VaultOpEnvelope(seq, "op-$seq", "tab", epoch, "op", payload, 1L)
    private fun op(seq: Long, payload: WbOpPayload) = op(seq, InternetSyncJson.encodeToString(WbOpPayload.serializer(), payload))

    private fun pull(root: Path, check: (DesktopWhiteboardStore) -> Unit) {
        val config = root.resolve(InternetSyncClient.CONFIG_FILE_NAME)
        if (!Files.exists(config)) {
            val paired = InternetSyncConfig("http://127.0.0.1:${hub.address.port}", "vault", "pc", "token", "PC", DeviceRole.READER, writerEpoch = 1L)
            Files.writeString(config, InternetSyncJson.encodeToString(InternetSyncConfig.serializer(), paired))
        }
        val store = DesktopWhiteboardStore(root)
        InternetSyncClient(store, root).use { it.pullOnce() }
        check(store)
        store.device!!.close()
        store.local.close()
    }

    @Test
    fun `an old mirror is converted and takes ops of both versions and of the server`(@TempDir root: Path) {
        Files.createDirectories(root.resolve("devices"))
        writeVersion1(DesktopWhiteboardStore.deviceFile(root, "vault"))
        // The tablet made "later" after the server's last look, and renamed the quiz that the server made.
        hubOps = listOf(
            hubChange(1, WbOpPayload.UpsertNote("quiz", "nb", "Quiz", updatedAt = 1)),
            hubChange(2, problemOp("p1", "quiz")),
        )
        tail = listOf(
            op(1, """{"op":"upsert_page","section_id":"s1","page_index":1,"page_id":"page-2"}"""),
            op(2, WbOpPayload.UpsertNote("quiz", "nb", "My quiz", updatedAt = 2)),
            op(3, WbOpPayload.UpsertNote("later", "nb", "Later", updatedAt = 3)),
            op(4, WbOpPayload.AddStrokes("s1/page-2", listOf(stroke("new")))),
        )
        pull(root) { store ->
            val mirror = store.device!!
            assertEquals(listOf(listOf("ink"), listOf("new")), mirror.document("s1")!!.pages.map { p -> p.strokes.map { it.id } })
            assertEquals(setOf("Limits", "My quiz", "Later"), mirror.manifest().notebooks.single().notes.map { it.name }.toSet())
        }

        hubOps = hubOps + hubChange(3, problemOp("p2", "newest")) + hubChange(4, problemOp("lost", "deleted")) + hubChange(5, problemOp("p3", "quiz"))
        tail = tail + op(5, WbOpPayload.UpsertNote("newest", "nb", "Newest", updatedAt = 4))
        pull(root) { store ->
            val items = store.device!!.manifest().notebooks.single().notes.associate { n -> n.name to n.items.map { it.id } }
            assertEquals(mapOf("Limits" to emptyList(), "My quiz" to listOf("p1", "p3"), "Later" to emptyList(), "Newest" to listOf("p2")), items)
        }
        assertEquals(5L to 5L, InternetSyncClient.loadConfig(root)!!.let { it.lastSeq to it.lastSourceSeq })
    }

    @Test
    fun `a new writer's snapshot replaces the mirror and the server's changes go on top`(@TempDir root: Path, @TempDir other: Path) {
        hubOps = listOf(hubChange(1, problemOp("p1", "s1")))
        val file = other.resolve("snapshot.db").also(::writeVersion1)
        snapshot = Files.readAllBytes(file)
        pull(root) { assertEquals(listOf("p1"), it.device!!.manifest().notebooks.single().notes.single().items.map { item -> item.id }) }
        epoch = 2
        pull(root) {
            assertEquals(listOf("p1"), it.device!!.manifest().notebooks.single().notes.single().items.map { item -> item.id })
            assertEquals("ink", it.device!!.document("s1")!!.pages.single().strokes.single().id)
        }
        assertEquals(2L, InternetSyncClient.loadConfig(root)!!.writerEpoch)
    }
}
