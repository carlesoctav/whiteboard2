package com.whiteboard2

import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.Source
import com.whiteboard2.model.WhiteboardJson
import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.InvitationKind
import com.whiteboard2.sync.wire.SourceAttachRequest
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.WbOpPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CoreOntologyTest {

    @Test
    fun notebookAndSourceRoundTripAndActiveResolution() {
        val src1 = Source(
            sha256 = "aaa111",
            name = "Linear Algebra.pdf",
            pageCount = 120,
            lastPage = 14,
            recentPages = listOf(14, 7),
            sortOrder = 0,
            origin = "mcp",
            externalSourceId = "ext-1",
            externalUrl = "https://example.org/linalg.pdf",
        )
        val src2 = Source(
            sha256 = "bbb222",
            name = "Notes.pdf",
            kind = "pdf",
            pageCount = 12,
            sortOrder = 1,
        )
        val nb = Notebook(
            id = "nb-1",
            name = "Math",
            color = "#34D399",
            updatedAt = 123456L,
            notes = listOf(NoteMeta(id = "sec-1", notebookId = "nb-1", name = "Week 1", pageCount = 3, updatedAt = 123456L)),
            sources = listOf(src1, src2),
            activeSourceSha256 = "bbb222",
        )

        assertEquals(src2, nb.activeSource)
        assertEquals(src1, nb.copy(activeSourceSha256 = "missing").activeSource)

        val manifest = NotebookManifest(
            notebooks = listOf(nb),
            activeNotebookId = "nb-1",
            activeNoteId = "sec-1",
        )
        val encoded = WhiteboardJson.encodeToString(NotebookManifest.serializer(), manifest)
        assertTrue(encoded.contains("\"active_source_sha256\":\"bbb222\""))
        assertTrue(encoded.contains("\"kind\":\"pdf\""))
        assertFalse(encoded.contains("active_pdf_sha256"))
        assertEquals(manifest, WhiteboardJson.decodeFromString(NotebookManifest.serializer(), encoded))
    }

    @Test
    fun internetSyncWireSourceOpsRoundTrip() {
        assertEquals("/sync/v1/sources/attach", SyncPaths.SOURCES_ATTACH)

        val ops: List<WbOpPayload> = listOf(
            WbOpPayload.UpsertNotebook(
                id = "nb-1",
                name = "Physics",
                activeSourceSha256 = "sha-1",
                updatedAt = 100L,
            ),
            WbOpPayload.UpsertSource(
                notebookId = "nb-1",
                source = Source(sha256 = "sha-1", name = "Paper.pdf", pageCount = 10),
            ),
            WbOpPayload.DeleteSource(
                notebookId = "nb-1",
                sha256 = "sha-1",
                deletedAt = 200L,
            ),
            WbOpPayload.SetActiveSource(
                notebookId = "nb-1",
                sha256 = "sha-1",
                updatedAt = 300L,
            ),
            WbOpPayload.UpdateSourceProgress(
                notebookId = "nb-1",
                sha256 = "sha-1",
                lastPage = 4,
                recentPages = listOf(4, 2, 1),
            ),
        )

        val expectedDiscriminators = listOf(
            "\"op\":\"upsert_notebook\"",
            "\"op\":\"upsert_source\"",
            "\"op\":\"delete_source\"",
            "\"op\":\"set_active_source\"",
            "\"op\":\"update_source_progress\"",
        )

        ops.zip(expectedDiscriminators).forEach { (op, discriminator) ->
            val raw = InternetSyncJson.encodeToString(WbOpPayload.serializer(), op)
            assertTrue(raw.contains(discriminator), "Expected $discriminator in $raw")
            assertEquals(op, InternetSyncJson.decodeFromString(WbOpPayload.serializer(), raw))
        }

        val sourceEnv = SourceOpEnvelope(
            sourceSeq = 7L,
            opId = "op-7",
            opType = SourceOpType.ATTACH_SOURCE,
            notebookId = "nb-1",
            sha256 = "sha-1",
            filename = "Paper.pdf",
            kind = "pdf",
            pageCount = 10,
            createdAt = 500L,
        )
        val envJson = InternetSyncJson.encodeToString(SourceOpEnvelope.serializer(), sourceEnv)
        assertTrue(envJson.contains("\"op_type\":\"ATTACH_SOURCE\""))
        assertEquals(sourceEnv, InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), envJson))

        val attachReq = SourceAttachRequest(
            notebookId = "nb-1",
            sha256 = "sha-1",
            filename = "Paper.pdf",
            kind = "pdf",
            pageCount = 10,
        )
        val reqJson = InternetSyncJson.encodeToString(SourceAttachRequest.serializer(), attachReq)
        assertEquals(attachReq, InternetSyncJson.decodeFromString(SourceAttachRequest.serializer(), reqJson))
    }

    @Test
    fun lanSyncProtocolSourceMessagesRoundTrip() {
        val syncSources: SyncMessage = SyncMessage.SyncNotebookSources(
            notebookId = "nb-1",
            sources = listOf(Source(sha256 = "sha-1", name = "Slides.pdf", pageCount = 24)),
            activeSourceSha256 = "sha-1",
        )
        val rawSync = ProtocolJson.encodeToString(SyncMessage.serializer(), syncSources)
        assertTrue(rawSync.contains("\"type\":\"sync_notebook_sources\""))
        assertTrue(rawSync.contains("\"active_source_sha256\":\"sha-1\""))
        assertEquals(syncSources, ProtocolJson.decodeFromString(SyncMessage.serializer(), rawSync))

        val reqSource: SyncMessage = SyncMessage.RequestSource(
            notebookId = "nb-1",
            sourceSha256 = "sha-1",
        )
        val rawReq = ProtocolJson.encodeToString(SyncMessage.serializer(), reqSource)
        assertTrue(rawReq.contains("\"type\":\"request_source\""))
        assertTrue(rawReq.contains("\"source_sha256\":\"sha-1\""))
        assertEquals(reqSource, ProtocolJson.decodeFromString(SyncMessage.serializer(), rawReq))
    }

    @Test
    fun invitationCodecRoundTripsWithoutHardcodedOrigin() {
        val idHex = "01".repeat(32)
        val secHex = "02".repeat(32)
        val token = InvitationCodec.encodeSetupHex("https://sync.example.test", idHex, secHex)
        val decoded = InvitationCodec.decode(token)
        assertNotNull(decoded)
        assertEquals(InvitationKind.SETUP, decoded.kind)
        assertEquals("https://sync.example.test", decoded.server)
        assertEquals(idHex, decoded.setupIdHex)
        assertEquals(secHex, decoded.setupSecretHex)
    }
}
