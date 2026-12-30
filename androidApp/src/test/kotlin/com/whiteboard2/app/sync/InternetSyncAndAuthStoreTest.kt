package com.whiteboard2.app.sync

import android.content.SharedPreferences
import com.sun.net.httpserver.HttpServer
import com.whiteboard2.app.data.opTypeName
import com.whiteboard2.app.data.sha256Hex
import com.whiteboard2.app.notebooklm.NotebookLmAuthStore
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.Source
import com.whiteboard2.model.Verdict
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.InvitationKind
import com.whiteboard2.sync.wire.WbOpPayload
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class InternetSyncAndAuthStoreTest {

    @Test
    fun credentialStorePersistsAndUpdatesSeqs() {
        val store = InternetSyncCredentialStore(InMemorySharedPreferences())
        assertFalse(store.load().isPaired)

        store.save(
            InternetSyncCredentials(
                serverOrigin = "https://sync.example.test",
                vaultId = "aa".repeat(32),
                deviceId = "dev-1",
                deviceToken = "secret-tok",
                role = DeviceRole.WRITER,
                writerEpoch = 1L,
                lastAckSeq = 0L,
                lastSourceSeq = 0L,
            ),
        )
        val loaded = store.load()
        assertTrue(loaded.isPaired)
        assertEquals(DeviceRole.WRITER, loaded.role)
        assertEquals(1L, loaded.writerEpoch)

        val updated = store.updateSeqs(lastAckSeq = 12L, lastSourceSeq = 3L, role = DeviceRole.READER, writerEpoch = 2L)
        assertEquals(12L, updated.lastAckSeq)
        assertEquals(3L, updated.lastSourceSeq)
        assertEquals(DeviceRole.READER, updated.role)
        assertEquals(2L, updated.writerEpoch)

        store.clear()
        assertFalse(store.load().isPaired)
    }

    @Test
    fun notebookLmAuthStoreImportsAdcJsonAndRefreshesToken() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var refreshCalls = 0
        server.createContext("/token") { exchange ->
            refreshCalls += 1
            val body = exchange.requestBody.readBytes().decodeToString()
            assertTrue(body.contains("grant_type=refresh_token"))
            assertTrue(body.contains("refresh_token=ref-999"))
            val resp = """{"access_token":"ya29.fresh","expires_in":3600}""".encodeToByteArray()
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val prefs = InMemorySharedPreferences()
            val authStore = NotebookLmAuthStore(
                prefs = prefs,
                tokenUrl = "http://127.0.0.1:${server.address.port}/token",
            )
            val cfg = authStore.importAdcJson(
                """{"client_id":"cid-1","client_secret":"csec-2","refresh_token":"ref-999","quota_project_id":"test-gcp-project"}""",
            )
            assertEquals("test-gcp-project", cfg.projectId)
            assertTrue(cfg.isConfigured)

            val http = OkHttpClient()
            val (tok1, proj1) = authStore.getValidAccessToken(http, nowMs = 1_000_000L)
            assertEquals("ya29.fresh", tok1)
            assertEquals("test-gcp-project", proj1)
            assertEquals(1, refreshCalls)

            // Second call within expiry uses cached token (no network hit)
            val (tok2, _) = authStore.getValidAccessToken(http, nowMs = 1_500_000L)
            assertEquals("ya29.fresh", tok2)
            assertEquals(1, refreshCalls)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun wbOpPayloadsEncodeWithMatchingOpTypeName() {
        val samples: List<WbOpPayload> = listOf(
            WbOpPayload.UpsertNotebook(id = "nb-1", name = "Math", updatedAt = 1L, origin = "notebooklm", externalNotebookId = "notebooks/1"),
            WbOpPayload.UpsertNote(id = "sec-1", notebookId = "nb-1", name = "Notes", updatedAt = 1L),
            WbOpPayload.DeleteNote("sec-1", 2L),
            WbOpPayload.PutItem(Item("p", ItemType.PROBLEM, "Title", "Body", notebookId = "nb-1")),
            WbOpPayload.PutNoteItem("sec-1", "p", "i", 1L),
            WbOpPayload.RemoveNoteItem("sec-1", "p", 2L),
            WbOpPayload.DeleteItem("p", 2L),
            WbOpPayload.AddMark(Mark("m", "p", Verdict.CORRECT, "", createdAt = 3L)),
            WbOpPayload.UnlockSolution("p", 4L),
            WbOpPayload.UpsertPage(pageId = "page-1", pageIndex = 0, noteId = "sec-1", background = WbPaperTemplate.GRID),
            WbOpPayload.DeletePage("page-1", 5L),
            WbOpPayload.DeletePageAt("sec-1", 1, 5L),
            WbOpPayload.RestorePage("page-1"),
            WbOpPayload.EraseStrokes("page-1", listOf("s"), 6L),
            WbOpPayload.UpsertSource(
                notebookId = "nb-1",
                source = Source(
                    sha256 = sha256Hex("pdf".encodeToByteArray()),
                    name = "a.pdf",
                    kind = "pdf",
                    origin = "notebooklm",
                    externalSourceId = "notebooks/1/sources/2",
                ),
            ),
            WbOpPayload.DeleteSource(notebookId = "nb-1", sha256 = "aa".repeat(32), deletedAt = 10L),
            WbOpPayload.SetActiveSource(notebookId = "nb-1", sha256 = "bb".repeat(32), updatedAt = 11L),
            WbOpPayload.UpdateSourceProgress(notebookId = "nb-1", sha256 = "bb".repeat(32), lastPage = 2, recentPages = listOf(2, 0)),
            WbOpPayload.SetActiveState(activeNotebookId = "nb-1", activeNoteId = "sec-1", docId = "p", activePage = 1, workedAt = 7L, theme = "dark"),
        )
        for (payload in samples) {
            val raw = InternetSyncJson.encodeToString(WbOpPayload.serializer(), payload)
            assertTrue(raw.contains("\"op\":\"${payload.opTypeName()}\""))
            val decoded = InternetSyncJson.decodeFromString(WbOpPayload.serializer(), raw)
            assertEquals(payload, decoded)
        }
    }

    @Test
    fun invitationCodecRoundTripsSetupAndDeviceTokens() {
        val setup = InvitationCodec.encodeSetupHex(
            server = "https://sync.example.test",
            setupIdHex = "11".repeat(32),
            setupSecretHex = "22".repeat(32),
        )
        val decodedSetup = InvitationCodec.decode(setup)
        assertNotNull(decodedSetup)
        assertEquals(InvitationKind.SETUP, decodedSetup!!.kind)
        assertEquals("11".repeat(32), decodedSetup.setupIdHex)
        assertEquals("22".repeat(32), decodedSetup.setupSecretHex)

        val invite = InvitationCodec.encodeDeviceHex(
            server = "https://sync.example.test",
            vaultIdHex = "aa".repeat(32),
            inviteHandleHex = "bb".repeat(32),
            pskHex = "cc".repeat(32),
        )
        val decodedInvite = InvitationCodec.decode(invite)
        assertNotNull(decodedInvite)
        assertEquals(InvitationKind.DEVICE, decodedInvite!!.kind)
        assertEquals("aa".repeat(32), decodedInvite.vaultIdHex)
        assertEquals("bb".repeat(32), decodedInvite.inviteHandleHex)
        assertEquals("cc".repeat(32), decodedInvite.pskHex)
    }
}

internal class InMemorySharedPreferences : SharedPreferences {
    private val map = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
    override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        map[key] as? MutableSet<String> ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearAll = false
        override fun putString(key: String?, value: String?) = apply { pending[key!!] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { pending[key!!] = values }
        override fun putInt(key: String?, value: Int) = apply { pending[key!!] = value }
        override fun putLong(key: String?, value: Long) = apply { pending[key!!] = value }
        override fun putFloat(key: String?, value: Float) = apply { pending[key!!] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { pending[key!!] = value }
        override fun remove(key: String?) = apply { pending[key!!] = null }
        override fun clear() = apply { clearAll = true }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            if (clearAll) map.clear()
            for ((k, v) in pending) {
                if (v == null) map.remove(k) else map[k] = v
            }
        }
    }
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}
