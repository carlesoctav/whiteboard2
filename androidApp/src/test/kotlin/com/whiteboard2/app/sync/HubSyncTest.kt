package com.whiteboard2.app.sync

import com.sun.net.httpserver.HttpServer
import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.app.data.JdbcDatabase
import com.whiteboard2.app.data.line
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.firstPageId
import com.whiteboard2.sync.wire.BootstrapDeclareResponse
import com.whiteboard2.sync.wire.BootstrapStatusResponse
import com.whiteboard2.sync.wire.DeviceListResponse
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.EpochTransitionResponse
import com.whiteboard2.sync.wire.INTERNET_SYNC_PROTOCOL_VERSION
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.ItemV2
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.SetupClaimResponse
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.TailAppendResponse
import com.whiteboard2.sync.wire.WbOpPayload
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** The tablet's sync against a small server. */
class HubSyncTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val messages = CopyOnWriteArrayList<String>()
    private val pushed = CopyOnWriteArrayList<String>()
    private val requestOrder = CopyOnWriteArrayList<String>()
    private val onBootstrapChunk = AtomicReference<(() -> Unit)?>(null)
    private var protocol = INTERNET_SYNC_PROTOCOL_VERSION
    private var claimSourceSeq = 0L
    private var hubOps = listOf<Pair<Long, String>>()
    private lateinit var store: AndroidWhiteboardStore
    private lateinit var prefs: InMemorySharedPreferences
    private lateinit var client: InternetWriterSyncClient

    @Before
    fun start() {
        fun answer(path: String, body: (request: String, query: String) -> Pair<Int, String>) = server.createContext(path) { exchange ->
            val (code, text) = body(exchange.requestBody.readBytes().decodeToString(), exchange.requestURI.query.orEmpty())
            val bytes = text.encodeToByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        answer("/") { _, _ -> 500 to "{}" }
        answer(SyncPaths.FEATURES) { _, _ -> 200 to """{"protocol_version":$protocol}""" }
        answer(SyncPaths.TAIL) { request, _ ->
            requestOrder += "tail"
            pushed += request
            200 to InternetSyncJson.encodeToString(TailAppendResponse.serializer(), TailAppendResponse(writerEpoch = 2L, headSeq = 5L, accepted = emptyList()))
        }
        answer(SyncPaths.BOOTSTRAP_CLAIM) { _, _ ->
            requestOrder += "claim"
            200 to InternetSyncJson.encodeToString(
                SetupClaimResponse.serializer(),
                SetupClaimResponse(
                    tenantId = "t1",
                    vaultId = "aa".repeat(32),
                    deviceId = "d-claim",
                    deviceToken = "tok-claim",
                    role = DeviceRole.WRITER,
                    writerEpoch = 1L,
                    headSeq = 0L,
                    sourceSeq = claimSourceSeq,
                ),
            )
        }
        answer(SyncPaths.PROMOTE) { _, _ ->
            requestOrder += "promote"
            200 to InternetSyncJson.encodeToString(
                EpochTransitionResponse.serializer(),
                EpochTransitionResponse(
                    vaultId = "aa".repeat(32),
                    activeWriterDeviceId = "d",
                    writerEpoch = 2L,
                    headSeq = 4L,
                ),
            )
        }
        answer(SyncPaths.BOOTSTRAP_DECLARE) { _, _ ->
            requestOrder += "bootstrap_declare"
            200 to InternetSyncJson.encodeToString(
                BootstrapDeclareResponse.serializer(),
                BootstrapDeclareResponse(
                    sessionId = "sess-1",
                    writerEpoch = 2L,
                    chunkSize = 4 * 1024 * 1024,
                    totalChunks = 1,
                    uploadedChunks = emptyList(),
                    expiresAt = Long.MAX_VALUE,
                ),
            )
        }
        answer("/sync/v1/bootstrap/sess-1/chunks/0") { _, _ ->
            requestOrder += "bootstrap_chunk"
            onBootstrapChunk.get()?.invoke()
            200 to InternetSyncJson.encodeToString(
                BootstrapStatusResponse.serializer(),
                BootstrapStatusResponse("sess-1", 2L, "uploading", 1L, 1, listOf(0), "00".repeat(32)),
            )
        }
        answer("/sync/v1/bootstrap/sess-1/publish") { _, _ ->
            requestOrder += "bootstrap_publish"
            200 to InternetSyncJson.encodeToString(
                BootstrapStatusResponse.serializer(),
                BootstrapStatusResponse("sess-1", 2L, "published", 1L, 1, listOf(0), "00".repeat(32)),
            )
        }
        answer(SyncPaths.DEVICES) { _, _ ->
            200 to InternetSyncJson.encodeToString(
                DeviceListResponse.serializer(),
                DeviceListResponse(
                    vaultId = "aa".repeat(32),
                    activeWriterDeviceId = "d",
                    writerEpoch = 2L,
                    headSeq = 5L,
                    sourceSeq = 0L,
                    devices = emptyList(),
                ),
            )
        }
        answer(SyncPaths.EVENTS) { _, _ -> 501 to "{}" }
        answer(SyncPaths.SOURCES_PULL) { _, query ->
            val after = query.substringAfter("after=").substringBefore("&").toLong()
            val ops = hubOps.filter { it.first > after }
            200 to """{"source_seq":${ops.lastOrNull()?.first ?: after},"ops":[${ops.joinToString(",") { it.second }}],"has_more":false}"""
        }
        server.start()

        store = AndroidWhiteboardStore(JdbcDatabase(folder.newFile("whiteboard.db")).apply { prepare() })
        store.createNotebook("Analysis", id = "nb", initialNoteId = "note")
        prefs = InMemorySharedPreferences()
        client = InternetWriterSyncClient(
            prefs = prefs, pdfsDir = folder.newFolder("pdfs"), cacheDir = folder.newFolder("cache"),
            store = store, deviceName = "test", onManifestUpdated = {}, onToast = { messages += it },
        )
        // Saved only now, so that the client's own loops don't run in this test.
        InternetSyncCredentialStore(prefs).save(
            InternetSyncCredentials(
                serverOrigin = "http://127.0.0.1:${server.address.port}", vaultId = "aa".repeat(32), deviceId = "d",
                deviceToken = "t", role = DeviceRole.WRITER, writerEpoch = 1L, lastAckSeq = 0L, lastSourceSeq = 0L,
            ),
        )
        store.onOutboxAppended = null
        store.recordOutboxOps = true
    }

    @After
    fun stop() {
        client.close()
        server.stop(0)
    }

    private fun lastSourceSeq() = InternetSyncCredentialStore(prefs).load().lastSourceSeq

    /** As a server before items could be in several notes has sent it. */
    private fun item(seq: Long, id: String, noteId: String = "note") = seq to InternetSyncJson.encodeToString(
        SourceOpEnvelope.serializer(),
        SourceOpEnvelope(
            seq, "o$seq", SourceOpType.CHANGE, "nb", createdAt = 1,
            change = WbOpPayload.UpsertItemV2(ItemV2(id, noteId, ItemType.PROBLEM, id, "Body")),
        ),
    )

    @Test
    fun anOldServerGetsNothingAndTheOutboxWaits() = runBlocking {
        protocol = 1
        store.addStrokes(firstPageId("note"), listOf(line("a")))
        val waiting = store.countOutbox()
        repeat(2) { assertThrows(OldServerException::class.java) { runBlocking { client.flushOutboxNow() } } }
        assertEquals(waiting, store.countOutbox())
        assertTrue(pushed.isEmpty())
        assertEquals(1, messages.size)
        assertTrue(messages.single().startsWith("Update the server"))

        protocol = INTERNET_SYNC_PROTOCOL_VERSION
        client.flushOutboxNow()
        assertEquals(0, store.countOutbox())
        assertEquals(1, pushed.size)
    }

    @Test
    fun badOpsDoNotBlockTheOnesAfterThem() = runBlocking {
        hubOps = listOf(
            item(1, "p1"),
            2L to """{"source_seq":2,"op_id":"x","op_type":"from_the_future","notebook_id":"nb","created_at":1}""",
            item(3, "p3", noteId = "gone"),
            item(4, "p4"),
        )
        client.pullHubSources()
        assertEquals(listOf("p1", "p4"), store.items("note").map { it.id }.sorted())
        assertEquals(4L, lastSourceSeq())
        assertEquals(1, messages.size)
        assertEquals("the server gets the items as ops of the writer", 2, store.peekOutbox().count { it.opType == "upsert_item" })
    }

    @Test
    fun aDownloadThatFailsIsTriedAgainLater() = runBlocking {
        val attach = InternetSyncJson.encodeToString(
            SourceOpEnvelope.serializer(),
            SourceOpEnvelope(2, "o2", SourceOpType.ATTACH_SOURCE, "nb", sha256 = "ab".repeat(32), filename = "b.pdf", createdAt = 1),
        )
        hubOps = listOf(item(1, "p1"), 2L to attach, item(3, "p3"))
        runCatching { client.pullHubSources() }
        assertEquals("the op stays, and what comes after it waits", 1L, lastSourceSeq())
        assertEquals(listOf("p1"), store.items("note").map { it.id })
        assertTrue(messages.isEmpty())
    }

    @Test
    fun aNewTabletGetsWhatTheHubMadeBefore() = runBlocking {
        claimSourceSeq = 3L
        hubOps = listOf(item(1, "early-1"), item(2, "early-2"), item(3, "early-3"))
        client.claimSetup(setupToken(), "tablet")
        // Explicitly pull (startLoops also runs asynchronously; sourceMutex serializes both).
        client.pullHubSources()
        assertEquals(listOf("early-1", "early-2", "early-3"), store.items("note").map { it.id }.sorted())
        assertEquals(3L, lastSourceSeq())
    }

    private fun setupToken() = InvitationCodec.encodeSetupHex(
        server = "http://127.0.0.1:${server.address.port}",
        setupIdHex = "11".repeat(32),
        setupSecretHex = "22".repeat(32),
    )

    private fun note(seq: Long, id: String, name: String) = seq to InternetSyncJson.encodeToString(
        SourceOpEnvelope.serializer(),
        SourceOpEnvelope(
            seq, "o$seq", SourceOpType.CHANGE, "nb", createdAt = 1,
            change = WbOpPayload.UpsertNote(id, "nb", name, updatedAt = 1),
        ),
    )

    private fun noteNames() = store.loadManifest().notebooks.single { it.id == "nb" }.notes.map { it.name }

    @Test
    fun pairingAgainDoesNotBringBackWhatWasDeletedOrRenamed() = runBlocking {
        claimSourceSeq = 2L
        hubOps = listOf(note(1, "x1", "Quiz 1"), note(2, "x2", "Quiz 2"))
        client.pullHubSources()
        store.renameNote("x1", "My quiz")
        store.deleteNote("x2")
        val mine = noteNames()
        assertTrue("My quiz" in mine && "Quiz 2" !in mine)

        // While it is still paired, and after it was unpaired.
        for (unpairs in listOf(false, true)) {
            if (unpairs) client.unpair()
            client.claimSetup(setupToken(), "tablet")
            client.pullHubSources()
            assertEquals("unpaired first: $unpairs", mine, noteNames())
        }

        hubOps = hubOps + note(3, "x3", "Quiz 3")
        client.pullHubSources()
        assertEquals((mine + "Quiz 3").sorted(), noteNames().sorted())
    }

    @Test
    fun aReaderThatBecomesTheWriterStillGetsWhatItSkipped() = runBlocking {
        claimSourceSeq = 3L
        hubOps = listOf(item(1, "early-1"), item(2, "early-2"), item(3, "late"))
        val credentials = InternetSyncCredentialStore(prefs)
        credentials.save(credentials.load().copy(role = DeviceRole.READER, lastSourceSeq = 2L)) // As joinAsReader leaves it.
        client.pullHubSources()
        client.claimSetup(setupToken(), "tablet")
        client.pullHubSources()
        assertEquals(listOf("early-1", "early-2", "late"), store.items("note").map { it.id }.sorted())
    }

    @Test
    fun anotherServerStartsFromTheBeginning() {
        val credentials = InternetSyncCredentialStore(prefs)
        credentials.addApplied("aa".repeat(32), from = 0, to = 7)
        assertEquals(7L, credentials.appliedSourceSeq("aa".repeat(32)))
        assertEquals(0L, credentials.appliedSourceSeq("bb".repeat(32)))
        credentials.addApplied("bb".repeat(32), from = 4, to = 9)
        assertEquals("1 to 4 are missing", 0L, credentials.appliedSourceSeq("bb".repeat(32)))
    }

    @Test
    fun promoteDeviceCapturesStrokesDrawnDuringBaselineUploadAndPushesAfterPublish() = runBlocking {
        store.recordOutboxOps = false
        var recordingDuringUpload = false
        onBootstrapChunk.set {
            recordingDuringUpload = store.recordOutboxOps
            store.addStrokes(firstPageId("note"), listOf(line("drawn-during-upload")))
        }

        client.promoteSelf(force = true)

        assertTrue("recordOutboxOps must be enabled before baseline upload", recordingDuringUpload)
        assertTrue("stroke drawn during upload must be pushed in tail", pushed.any { "drawn-during-upload" in it })
        val publishIdx = requestOrder.indexOf("bootstrap_publish")
        val tailIdx = requestOrder.indexOf("tail")
        assertTrue("publish must happen before tail ($requestOrder)", publishIdx in 0 until tailIdx)
        assertEquals(0, store.countOutbox())
    }
}
