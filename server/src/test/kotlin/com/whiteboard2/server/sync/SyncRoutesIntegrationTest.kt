package com.whiteboard2.server.sync

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.RecentPage
import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WbReader
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.Item
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.firstPageId
import com.whiteboard2.server.render.RenderTarget
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.sync.wire.INTERNET_SYNC_PROTOCOL_VERSION
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.BlobCompleteRequest
import com.whiteboard2.sync.wire.BlobDeclareRequest
import com.whiteboard2.sync.wire.BlobDeclareResponse
import com.whiteboard2.sync.wire.BlobStatusResponse
import com.whiteboard2.sync.wire.BootstrapDeclareRequest
import com.whiteboard2.sync.wire.BootstrapDeclareResponse
import com.whiteboard2.sync.wire.BootstrapPublishRequest
import com.whiteboard2.sync.wire.BootstrapStatusResponse
import com.whiteboard2.sync.wire.DeviceListResponse
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.EpochTransitionResponse
import com.whiteboard2.sync.wire.HandoffRequest
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.InvitationKind
import com.whiteboard2.sync.wire.InviteAdmitRequest
import com.whiteboard2.sync.wire.InviteAdmitResponse
import com.whiteboard2.sync.wire.InviteMailboxResponse
import com.whiteboard2.sync.wire.InvitePostRequest
import com.whiteboard2.sync.wire.InviteRegisterRequest
import com.whiteboard2.sync.wire.PromoteWriterRequest
import com.whiteboard2.sync.wire.SetupClaimRequest
import com.whiteboard2.sync.wire.SetupClaimResponse
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.SourcePullResponse
import com.whiteboard2.sync.wire.SyncErrorBody
import com.whiteboard2.sync.wire.SyncErrorCode
import com.whiteboard2.sync.wire.SyncFeaturesResponse
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.TailAppendItem
import com.whiteboard2.sync.wire.TailAppendRequest
import com.whiteboard2.sync.wire.TailAppendResponse
import com.whiteboard2.sync.wire.TailPullResponse
import com.whiteboard2.sync.wire.TailResolveRequest
import com.whiteboard2.sync.wire.TailResolveResponse
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.CryptoUtil
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncRoutesIntegrationTest {

    @Test
    fun invitationCodecRoundTripAndValidation() {
        val origin = "https://wb.example.test"
        val setupId = CryptoUtil.randomHex(32)
        val setupSecret = CryptoUtil.randomHex(32)
        val setupText = InvitationCodec.encodeSetupHex(origin, setupId, setupSecret)
        assertTrue(setupText.startsWith(InvitationCodec.SETUP_PREFIX))

        val decodedSetup = InvitationCodec.decode("  $setupText\n")
        assertNotNull(decodedSetup)
        assertEquals(InvitationKind.SETUP, decodedSetup.kind)
        assertEquals(origin, decodedSetup.server)
        assertEquals(setupId, decodedSetup.setupIdHex)
        assertEquals(setupSecret, decodedSetup.setupSecretHex)
        assertEquals("DecodedInvitation([REDACTED])", decodedSetup.toString())

        val vaultId = CryptoUtil.randomHex(32)
        val handle = CryptoUtil.randomHex(32)
        val psk = CryptoUtil.randomHex(32)
        val deviceText = InvitationCodec.encodeDeviceHex(origin, vaultId, handle, psk)
        assertTrue(deviceText.startsWith(InvitationCodec.DEVICE_PREFIX))
        // Must stay strictly in QR Alphanumeric set (A-Z, 0-9, :)
        assertTrue(deviceText.all { it in 'A'..'Z' || it in '0'..'9' || it == ':' })

        val decodedDevice = InvitationCodec.decode(deviceText.lowercase())
        assertNotNull(decodedDevice)
        assertEquals(InvitationKind.DEVICE, decodedDevice.kind)
        assertEquals(origin, decodedDevice.server)
        assertEquals(vaultId, decodedDevice.vaultIdHex)
        assertEquals(handle, decodedDevice.inviteHandleHex)
        assertEquals(psk, decodedDevice.pskHex)

        // Reject invalid tokens / trailing path / truncated strings
        assertNull(InvitationCodec.decode(deviceText.dropLast(1)))
        assertNull(InvitationCodec.decode("WB2:1890"))
        assertFailsWith<IllegalArgumentException> {
            InvitationCodec.encodeSetupHex("https://example.com/path", setupId, setupSecret)
        }
    }

    @Test
    fun terminalQrAndSetupCliBootstrap(@TempDir tempDir: File) {
        assertEquals("http://127.0.0.1:8080", ServerConfig.DEFAULT_PUBLIC_ORIGIN)
        val defaultCfg = ServerConfig.fromEnv(mapOf("WB2_DATA_DIR" to tempDir.absolutePath))
        assertEquals("http://127.0.0.1:8080", defaultCfg.publicOrigin)

        val origin = "https://wb.example.test"
        val fullOutput = SyncCliBootstrap.runSetupCommand(listOf("--url", origin), defaultCfg)
        val lines = fullOutput.lines()
        assertTrue(lines.size > 10, "Expected QR lines above token")
        val tokenLine = lines.last()
        assertTrue(tokenLine.startsWith(InvitationCodec.SETUP_PREFIX))
        val decoded = InvitationCodec.decode(tokenLine)
        assertNotNull(decoded)
        assertEquals(origin, decoded.server)

        // Verify the rendered half-block QR decodes cleanly back to the exact token!
        val qrLines = lines.dropLast(1)
        assertTrue(qrLines.all { line -> line.all { ch -> ch == '█' || ch == '▀' || ch == '▄' || ch == ' ' } })
        val qrWidth = qrLines.first().length
        val qrHeight = qrLines.size * 2
        val scale = 8
        val imgW = qrWidth * scale
        val imgH = qrHeight * scale
        val pixels = IntArray(imgW * imgH)
        for (row in qrLines.indices) {
            val line = qrLines[row]
            for (x in 0 until qrWidth) {
                val ch = line[x]
                val topLight = ch == '█' || ch == '▀'
                val bottomLight = ch == '█' || ch == '▄'
                val topRgb = if (topLight) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                val bottomRgb = if (bottomLight) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                for (sy in 0 until scale) {
                    for (sx in 0 until scale) {
                        pixels[(row * 2 * scale + sy) * imgW + (x * scale + sx)] = topRgb
                        pixels[((row * 2 + 1) * scale + sy) * imgW + (x * scale + sx)] = bottomRgb
                    }
                }
            }
        }
        val decodedQr = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(imgW, imgH, pixels))),
            mapOf(DecodeHintType.TRY_HARDER to true),
        ).text
        assertEquals(tokenLine, decodedQr)

        // --invitation-only prints only the raw token without QR
        val rawOutput = SyncCliBootstrap.runSetupCommand(listOf("--url", origin, "--invitation-only"), defaultCfg)
        assertTrue(rawOutput.startsWith(InvitationCodec.SETUP_PREFIX))
        assertTrue('\n' !in rawOutput)
    }

    @Test
    fun endToEndSyncBootstrapTailBlobsSourcesHandoffAndProjector(@TempDir tempDir: File) = testApplication {
        val cfg = ServerConfig(
            bindHost = "127.0.0.1",
            bindPort = 8080,
            dataDir = tempDir,
            publicOrigin = "https://wb.example.test",
            mcpPat = "test-pat",
            adminPassword = "secret",
            hmacSecret = CryptoUtil.randomHex(32),
        )
        val service = SyncService.open(cfg)
        application {
            routing {
                installSyncRoutes(service)
            }
        }

        try {
            // 1. Generate 1h setup token via CLI helper & claim as Android WRITER (epoch 1)
            val setupToken = SyncCliBootstrap.runSetupCommand(listOf("--url", cfg.publicOrigin, "--invitation-only"), cfg)
            val decodedSetup = InvitationCodec.decode(setupToken)!!
            assertEquals(cfg.publicOrigin, decodedSetup.server)

            val claimResp = client.post(SyncPaths.BOOTSTRAP_CLAIM) {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(
                    InternetSyncJson.encodeToString(
                        SetupClaimRequest.serializer(),
                        SetupClaimRequest(decodedSetup.setupIdHex, decodedSetup.setupSecretHex, "Galaxy Tab S9"),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, claimResp.status)
            val writer = InternetSyncJson.decodeFromString(SetupClaimResponse.serializer(), claimResp.bodyAsText())
            assertEquals(DeviceRole.WRITER, writer.role)
            assertEquals(1L, writer.writerEpoch)

            // 2. Upload chunked SQLite baseline snapshot -> publish -> verify MirrorAccess read-only
            val baselineFile = createSeedWhiteboardDb(File(tempDir, "android-seed.db"))
            val baselineBytes = baselineFile.readBytes()
            val baselineSha = CryptoUtil.sha256Hex(baselineBytes)
            val splitAt = baselineBytes.size / 2

            val declareBsResp = client.post(SyncPaths.BOOTSTRAP_DECLARE) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(
                    InternetSyncJson.encodeToString(
                        BootstrapDeclareRequest.serializer(),
                        BootstrapDeclareRequest(
                            writerEpoch = writer.writerEpoch,
                            totalBytes = baselineBytes.size.toLong(),
                            chunkSize = splitAt,
                            totalChunks = 2,
                            sha256 = baselineSha,
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, declareBsResp.status)
            val bsDeclared = InternetSyncJson.decodeFromString(BootstrapDeclareResponse.serializer(), declareBsResp.bodyAsText())

            assertEquals(
                HttpStatusCode.OK,
                client.put(SyncPaths.bootstrapChunk(bsDeclared.sessionId, 0)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(baselineBytes.copyOfRange(0, splitAt))
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.put(SyncPaths.bootstrapChunk(bsDeclared.sessionId, 1)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(baselineBytes.copyOfRange(splitAt, baselineBytes.size))
                }.status,
            )
            val pubResp = client.post(SyncPaths.bootstrapPublish(bsDeclared.sessionId)) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(InternetSyncJson.encodeToString(BootstrapPublishRequest.serializer(), BootstrapPublishRequest(baselineSha, headSeq = 0L)))
            }
            assertEquals(HttpStatusCode.OK, pubResp.status)
            val pubStatus = InternetSyncJson.decodeFromString(BootstrapStatusResponse.serializer(), pubResp.bodyAsText())
            assertEquals("published", pubStatus.status)

            // MirrorAccess opens strictly read-only (?mode=ro + PRAGMA query_only=ON)
            service.mirrorAccess.openReadOnlyConnection(writer.vaultId).use { ro ->
                val nbName = ro.createStatement().use { st ->
                    st.executeQuery("SELECT name FROM notebooks WHERE id = 'nb-seed'").use { rs ->
                        assertTrue(rs.next())
                        rs.getString(1)
                    }
                }
                assertEquals("Seed Notebook", nbName)
                assertFailsWith<SQLException> {
                    ro.createStatement().use { it.execute("DELETE FROM notebooks") }
                }
            }

            // 3. Pair Desktop as READER via WB2: invite flow
            val inviteHandle = CryptoUtil.randomHex(32)
            assertEquals(
                HttpStatusCode.OK,
                client.post(SyncPaths.ENROLLMENT_REGISTER) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(InternetSyncJson.encodeToString(InviteRegisterRequest.serializer(), InviteRegisterRequest(inviteHandle, DeviceRole.READER)))
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post(SyncPaths.ENROLLMENT_POST) {
                    setBody(InternetSyncJson.encodeToString(InvitePostRequest.serializer(), InvitePostRequest(writer.vaultId, inviteHandle, "Fedora Desktop")))
                }.status,
            )
            val admitResp = client.post(SyncPaths.ENROLLMENT_ADMIT) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(InternetSyncJson.encodeToString(InviteAdmitRequest.serializer(), InviteAdmitRequest(inviteHandle, DeviceRole.READER)))
            }
            assertEquals(HttpStatusCode.OK, admitResp.status)
            val admitted = InternetSyncJson.decodeFromString(InviteAdmitResponse.serializer(), admitResp.bodyAsText())
            assertEquals(DeviceRole.READER, admitted.device.role)

            val mailboxResp = client.get(SyncPaths.enrollmentMailbox(inviteHandle))
            val mailbox = InternetSyncJson.decodeFromString(InviteMailboxResponse.serializer(), mailboxResp.bodyAsText())
            assertEquals("admitted", mailbox.status)
            val readerToken = mailbox.deviceToken!!

            // Reader can download latest baseline
            val latestBsResp = client.get(SyncPaths.BOOTSTRAP_LATEST) {
                header(HttpHeaders.Authorization, "Bearer $readerToken")
            }
            assertEquals(HttpStatusCode.OK, latestBsResp.status)
            assertEquals("1", latestBsResp.headers["X-Writer-Epoch"])
            assertTrue(latestBsResp.bodyAsBytes().size >= 16)

            // 4. READER cannot push tail ops -> 403 WRITER_ROLE_REQUIRED
            val strokeOp = WbOpPayload.AddStrokes(
                pageId = firstPageId("sec-seed"),
                strokes = listOf(
                    WbStroke(
                        id = "st-1",
                        color = "#eceef2",
                        size = 4f,
                        tool = WbTool.LINE,
                        points = listOf(WbPoint(10f, 10f), WbPoint(100f, 100f)),
                    ),
                ),
            )
            val strokePayloadJson = InternetSyncJson.encodeToString(WbOpPayload.serializer(), strokeOp)
            val readerPush = client.post(SyncPaths.TAIL) {
                header(HttpHeaders.Authorization, "Bearer $readerToken")
                setBody(
                    InternetSyncJson.encodeToString(
                        TailAppendRequest.serializer(),
                        TailAppendRequest(1L, 0L, listOf(TailAppendItem("op-reader", "add_strokes", strokePayloadJson))),
                    ),
                )
            }
            assertEquals(HttpStatusCode.Forbidden, readerPush.status)
            val readerErr = InternetSyncJson.decodeFromString(SyncErrorBody.serializer(), readerPush.bodyAsText())
            assertEquals(SyncErrorCode.WRITER_ROLE_REQUIRED, readerErr.error)

            // 5. WRITER pushes incremental tail op -> projected into mirror SQLite
            val writerPush = client.post(SyncPaths.TAIL) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(
                    InternetSyncJson.encodeToString(
                        TailAppendRequest.serializer(),
                        TailAppendRequest(1L, 0L, listOf(TailAppendItem("op-stroke-1", "add_strokes", strokePayloadJson))),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, writerPush.status)
            val pushed = InternetSyncJson.decodeFromString(TailAppendResponse.serializer(), writerPush.bodyAsText())
            assertEquals(1L, pushed.headSeq)

            // Verify Whiteboard2Projector materialized stroke into epoch-1.sqlite
            service.mirrorAccess.openReadOnlyConnection(writer.vaultId).use { ro ->
                val count = ro.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM strokes WHERE id = 'st-1'").use { rs ->
                        assertTrue(rs.next())
                        rs.getInt(1)
                    }
                }
                assertEquals(1, count)
            }

            // Reader pulls tail & resolves ops
            val pullResp = client.get("${SyncPaths.TAIL}?after=0&limit=50") {
                header(HttpHeaders.Authorization, "Bearer $readerToken")
            }
            val pulled = InternetSyncJson.decodeFromString(TailPullResponse.serializer(), pullResp.bodyAsText())
            assertEquals(1, pulled.ops.size)
            assertEquals("op-stroke-1", pulled.ops.first().opId)

            val resolveResp = client.post(SyncPaths.TAIL_RESOLVE) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(InternetSyncJson.encodeToString(TailResolveRequest.serializer(), TailResolveRequest(listOf("op-stroke-1", "op-none"))))
            }
            val resolved = InternetSyncJson.decodeFromString(TailResolveResponse.serializer(), resolveResp.bodyAsText())
            assertEquals(mapOf("op-stroke-1" to 1L), resolved.found)
            assertEquals(listOf("op-none"), resolved.absent)

            // 6. Chunked Blob Upload + SHA-256 verification + Download
            val pdfBytes = ("%PDF-1.7\n" + "0123456789".repeat(500)).encodeToByteArray()
            val pdfSha = CryptoUtil.sha256Hex(pdfBytes)
            val blobHalf = pdfBytes.size / 2

            val bDecl = InternetSyncJson.decodeFromString(
                BlobDeclareResponse.serializer(),
                client.post(SyncPaths.BLOBS_DECLARE) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(
                        InternetSyncJson.encodeToString(
                            BlobDeclareRequest.serializer(),
                            BlobDeclareRequest(pdfSha, "application/pdf", pdfBytes.size.toLong(), blobHalf, 2),
                        ),
                    )
                }.bodyAsText(),
            )
            assertEquals(false, bDecl.alreadyComplete)
            assertEquals(
                HttpStatusCode.OK,
                client.put(SyncPaths.blobChunk(pdfSha, 0)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(pdfBytes.copyOfRange(0, blobHalf))
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.put(SyncPaths.blobChunk(pdfSha, 1)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(pdfBytes.copyOfRange(blobHalf, pdfBytes.size))
                }.status,
            )
            val bComplete = InternetSyncJson.decodeFromString(
                BlobStatusResponse.serializer(),
                client.post(SyncPaths.blobComplete(pdfSha)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(InternetSyncJson.encodeToString(BlobCompleteRequest.serializer(), BlobCompleteRequest(pdfSha)))
                }.bodyAsText(),
            )
            assertEquals("complete", bComplete.status)

            val downloadedPdf = client.get(SyncPaths.blobDownload(pdfSha)) {
                header(HttpHeaders.Authorization, "Bearer $readerToken")
            }
            assertEquals(HttpStatusCode.OK, downloadedPdf.status)
            assertContentEquals(pdfBytes, downloadedPdf.bodyAsBytes())

            // 7. Hub-Managed Source Ops (MCP creates notebook + attaches source -> projected & pullable without touching strokes!)
            val nbSrc = service.mirrorAccess.appendCreateNotebookSourceOp(writer.vaultId, "nb-mcp-1", "Linear Algebra", "#34D399")
            assertEquals(1L, nbSrc.sourceSeq)
            assertEquals("#34D399", nbSrc.color)
            val pdfSrc = service.mirrorAccess.appendAttachSourceOp(writer.vaultId, "nb-mcp-1", pdfSha, "strang.pdf", 420)
            assertEquals(2L, pdfSrc.sourceSeq)

            // An older app doesn't know every change, so it gets none and asks again after its update.
            val oldApp = client.get("${SyncPaths.SOURCES_PULL}?after=0") { header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}") }
            assertEquals(426, oldApp.status.value)
            val nothingNew = client.get("${SyncPaths.SOURCES_PULL}?after=2") { header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}") }
            assertEquals(200, nothingNew.status.value)

            val srcPullResp = client.get(SyncPaths.sourcesPullAfter(0)) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
            }
            val srcPulled = InternetSyncJson.decodeFromString(SourcePullResponse.serializer(), srcPullResp.bodyAsText())
            assertEquals(2L, srcPulled.sourceSeq)
            assertEquals(listOf(SourceOpType.CREATE_NOTEBOOK, SourceOpType.ATTACH_SOURCE), srcPulled.ops.map { it.opType })

            // Verify mirror has nb-mcp-1 + strang.pdf AND existing stroke st-1 is untouched!
            service.mirrorAccess.openReadOnlyConnection(writer.vaultId).use { ro ->
                ro.createStatement().use { st ->
                    st.executeQuery("SELECT name, color, origin FROM notebooks WHERE id = 'nb-mcp-1'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("Linear Algebra", rs.getString(1))
                        assertEquals("#34D399", rs.getString(2))
                        assertEquals("mcp", rs.getString(3))
                    }
                    st.executeQuery("SELECT name, kind, page_count FROM sources WHERE notebook_id = 'nb-mcp-1' AND sha256 = '$pdfSha'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("strang.pdf", rs.getString(1))
                        assertEquals("pdf", rs.getString(2))
                        assertEquals(420, rs.getInt(3))
                    }
                    st.executeQuery("SELECT COUNT(*) FROM strokes WHERE id = 'st-1'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(1, rs.getInt(1))
                    }
                }
            }

            // 8. Graceful Handoff (Tablet -> Desktop) + 409 STALE_WRITER_EPOCH + Force Promote
            val handoffResp = client.post(SyncPaths.HANDOFF) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(
                    InternetSyncJson.encodeToString(
                        HandoffRequest.serializer(),
                        HandoffRequest(admitted.device.deviceId, expectedEpoch = 1L, finalSeq = 1L),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, handoffResp.status)
            val handedOff = InternetSyncJson.decodeFromString(EpochTransitionResponse.serializer(), handoffResp.bodyAsText())
            assertEquals(2L, handedOff.writerEpoch)
            assertEquals(admitted.device.deviceId, handedOff.activeWriterDeviceId)

            // New writer trying stale epoch 1 gets 409 STALE_WRITER_EPOCH
            val stalePush = client.post(SyncPaths.TAIL) {
                header(HttpHeaders.Authorization, "Bearer $readerToken")
                setBody(
                    InternetSyncJson.encodeToString(
                        TailAppendRequest.serializer(),
                        TailAppendRequest(writerEpoch = 1L, baseSeq = 1L, ops = listOf(TailAppendItem("op-stale", "add_strokes", strokePayloadJson))),
                    ),
                )
            }
            assertEquals(HttpStatusCode.Conflict, stalePush.status)
            val staleErr = InternetSyncJson.decodeFromString(SyncErrorBody.serializer(), stalePush.bodyAsText())
            assertEquals(SyncErrorCode.STALE_WRITER_EPOCH, staleErr.error)
            assertEquals(2L, staleErr.currentEpoch)

            // Force promote Tablet back -> epoch 3
            val promoteResp = client.post(SyncPaths.PROMOTE) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(
                    InternetSyncJson.encodeToString(
                        PromoteWriterRequest.serializer(),
                        PromoteWriterRequest(writer.deviceId, force = true),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, promoteResp.status)
            val promoted = InternetSyncJson.decodeFromString(EpochTransitionResponse.serializer(), promoteResp.bodyAsText())
            assertEquals(3L, promoted.writerEpoch)

            val devList = InternetSyncJson.decodeFromString(
                DeviceListResponse.serializer(),
                client.get(SyncPaths.DEVICES) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                }.bodyAsText(),
            )
            assertEquals(2, devList.devices.size)
            assertEquals(3L, devList.writerEpoch)
            assertEquals(writer.deviceId, devList.activeWriterDeviceId)

            val meta = service.mirrorAccess.getMirrorMeta(writer.vaultId)
            assertEquals("Galaxy Tab S9", meta.writerDeviceName)
            assertEquals(3L, meta.writerEpoch)
            assertEquals(1L, meta.syncSeq)
            assertEquals(2L, meta.sourceSeq)

            // 9. GET /sync/v1/features capability probe (default self-host values)
            val featuresResp = client.get(SyncPaths.FEATURES)
            assertEquals(HttpStatusCode.OK, featuresResp.status)
            val features = InternetSyncJson.decodeFromString(SyncFeaturesResponse.serializer(), featuresResp.bodyAsText())
            assertEquals(INTERNET_SYNC_PROTOCOL_VERSION, features.protocolVersion)
            assertEquals(false, features.presignedBlobs)
            assertEquals(true, features.sseEnabled)
        } finally {
            service.close()
        }
    }

    @Test
    fun syncRouteOptionsPresignedBlobsAndDisabledSse(@TempDir tempDir: File) = testApplication {
        val cfg = ServerConfig(
            bindHost = "127.0.0.1",
            bindPort = 8080,
            dataDir = tempDir,
            publicOrigin = "https://saas.immergreen.tech",
            mcpPat = "pat",
            adminPassword = "secret",
            hmacSecret = CryptoUtil.randomHex(32),
        )
        val service = SyncService.open(cfg)
        val options = SyncRouteOptions(
            sseEnabled = false,
            presignedBlobs = true,
            presignedUploadUrl = { tenantId, sha256, _, _ -> "https://r2.example.test/put/$tenantId/$sha256" },
            presignedDownloadUrl = { tenantId, sha256 -> "https://r2.example.test/get/$tenantId/$sha256" },
        )
        application {
            routing {
                installSyncRoutes(service, options)
            }
        }

        try {
            val featuresResp = client.get(SyncPaths.FEATURES)
            assertEquals(HttpStatusCode.OK, featuresResp.status)
            val features = InternetSyncJson.decodeFromString(SyncFeaturesResponse.serializer(), featuresResp.bodyAsText())
            assertEquals(true, features.presignedBlobs)
            assertEquals(false, features.sseEnabled)

            val setupToken = service.generateSetupToken(cfg.publicOrigin)
            val decoded = InvitationCodec.decode(setupToken)!!
            val writer = InternetSyncJson.decodeFromString(
                SetupClaimResponse.serializer(),
                client.post(SyncPaths.BOOTSTRAP_CLAIM) {
                    setBody(
                        InternetSyncJson.encodeToString(
                            SetupClaimRequest.serializer(),
                            SetupClaimRequest(decoded.setupIdHex, decoded.setupSecretHex, "Tablet"),
                        ),
                    )
                }.bodyAsText(),
            )

            // SSE returns 405 when disabled
            val sseResp = client.get(SyncPaths.EVENTS) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
            }
            assertEquals(HttpStatusCode.MethodNotAllowed, sseResp.status)

            // Blob declare returns presigned uploadUrl
            val sha = CryptoUtil.sha256Hex("hello".encodeToByteArray())
            val declResp = InternetSyncJson.decodeFromString(
                BlobDeclareResponse.serializer(),
                client.post(SyncPaths.BLOBS_DECLARE) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(
                        InternetSyncJson.encodeToString(
                            BlobDeclareRequest.serializer(),
                            BlobDeclareRequest(sha, "application/pdf", 5L, 5, 1),
                        ),
                    )
                }.bodyAsText(),
            )
            assertEquals("https://r2.example.test/put/${writer.tenantId}/$sha", declResp.uploadUrl)

            // Blob download responds 307 Temporary Redirect without reading local disk
            val noRedirect = createClient { followRedirects = false }
            val dlResp = noRedirect.get(SyncPaths.blobDownload(sha)) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
            }
            assertEquals(HttpStatusCode.TemporaryRedirect, dlResp.status)
            assertEquals("https://r2.example.test/get/${writer.tenantId}/$sha", dlResp.headers[HttpHeaders.Location])
        } finally {
            service.close()
        }
    }

    @Test
    fun customVaultMirrorProjectorBypassesLocalSqliteInRendererAndSyncService(@TempDir tempDir: File) = testApplication {
        val cfg = ServerConfig(
            bindHost = "127.0.0.1",
            bindPort = 8080,
            dataDir = tempDir,
            publicOrigin = "https://saas.immergreen.tech",
            mcpPat = "pat",
            adminPassword = "secret",
            hmacSecret = CryptoUtil.randomHex(32),
        )

        var baselinePublished = false
        var appliedOpsCount = 0
        var carriedEpoch = 0L

        val service = SyncService.open(cfg) { svc ->
            object : VaultMirrorProjector {
                override fun defaultVaultId(): String = svc.config.defaultVaultId
                override fun getMirrorMeta(vaultId: String): MirrorMeta = MirrorMeta(
                    tenantId = "t-turso",
                    vaultId = vaultId,
                    writerDeviceId = "dev-1",
                    writerDeviceName = "Turso Tab",
                    writerEpoch = 1L,
                    syncSeq = appliedOpsCount.toLong(),
                    sourceSeq = 0L,
                    lastSyncedAt = 1_000L,
                    writerOnline = svc.isDeviceOnline(vaultId, "dev-1"),
                )

                override fun mirrorDbFile(vaultId: String): File? = null
                override fun openReadOnlyConnection(vaultId: String): java.sql.Connection =
                    throw UnsupportedOperationException("Direct Turso projector has no local SQLite file")

                override fun <T> read(vaultId: String, block: (com.whiteboard2.db.WbReader) -> T): T =
                    throw UnsupportedOperationException("Direct Turso projector has no local SQLite file")

                override fun resolveBlobFile(tenantId: String, sha256: String): File? =
                    svc.blobStore.resolve(tenantId, sha256)

                override fun putBlobBytes(tenantId: String, sha256: String, contentType: String, bytes: ByteArray): File =
                    svc.blobStore.putBytes(tenantId, sha256, bytes)

                override fun publishBaseline(vaultId: String, writerEpoch: Long, sourceFile: File, baseSeq: Long) {
                    baselinePublished = true
                }

                override fun createConsistentSnapshot(vaultId: String): MirrorSnapshot {
                    val bytes = "SQLite format 3\u0000stub".encodeToByteArray()
                    return MirrorSnapshot(bytes, CryptoUtil.sha256Hex(bytes), 1L, appliedOpsCount.toLong(), 0L)
                }

                override fun applyVaultOps(vaultId: String, writerEpoch: Long, ops: List<com.whiteboard2.synccore.VaultOpRecord>) {
                    appliedOpsCount += ops.size
                }

                override fun carryForwardMirrorOnEpochBump(vaultId: String, newEpoch: Long) {
                    carriedEpoch = newEpoch
                }

                override fun appendCreateNotebookSourceOp(
                    vaultId: String,
                    notebookId: String,
                    name: String,
                    colorHex: String,
                    origin: String,
                ): SourceOpEnvelope = throw UnsupportedOperationException()

                override fun appendAttachSourceOp(
                    vaultId: String,
                    notebookId: String,
                    sha256: String,
                    filename: String,
                    pageCount: Int,
                    kind: String,
                    origin: String,
                    externalSourceId: String,
                    externalUrl: String,
                ): SourceOpEnvelope = throw UnsupportedOperationException()

                override fun readManifest(vaultId: String): NotebookManifest = NotebookManifest(
                    notebooks = listOf(
                        Notebook(
                            id = "nb-turso",
                            name = "Turso Notes",
                            color = "#7AA2CC",
                            updatedAt = 2_000L,
                            notes = listOf(
                                NoteMeta(
                                    id = "sec-turso",
                                    notebookId = "nb-turso",
                                    name = "Page 1",
                                    pageCount = 1,
                                    updatedAt = 2_000L,
                                ),
                            ),
                        ),
                    ),
                    activeNotebookId = "nb-turso",
                    activeNoteId = "sec-turso",
                )

                override fun readRecentPages(vaultId: String, limit: Int): List<RecentPage> = listOf(
                    RecentPage(
                        notebookId = "nb-turso",
                        notebookName = "Turso Notes",
                        noteId = "sec-turso",
                        noteName = "Page 1",
                        noteType = NoteType.NOTE,
                        problemId = null,
                        problemTitle = null,
                        pageId = "page-1",
                        pageNumber = 1,
                        strokeCount = 1,
                        imageCount = 0,
                        isActive = true,
                        updatedAt = 2_000L,
                    ),
                )

                override fun readItems(vaultId: String, noteId: String): List<Item> = emptyList()

                override fun readItemsWithoutNote(vaultId: String): List<Item> = emptyList()

                override fun change(vaultId: String, notebookId: String, make: (WbReader) -> List<WbOpPayload>): List<SourceOpEnvelope> =
                    throw UnsupportedOperationException()

                override fun readDocument(vaultId: String, docId: String): WbDocument = WbDocument(
                    activePage = 0,
                    pages = listOf(
                        WbPage(
                            id = "page-1",
                            background = WbPaperTemplate.DOTS,
                            strokes = listOf(
                                WbStroke(
                                    id = "st-turso",
                                    color = "#eceef2",
                                    size = 5f,
                                    tool = WbTool.LINE,
                                    points = listOf(WbPoint(10f, 10f), WbPoint(120f, 120f)),
                                ),
                            ),
                        ),
                    ),
                )
            }
        }

        try {
            val renderer = Wb2Renderer(service.mirrorAccess, cfg.cacheDir)
            val manifest = renderer.readManifest(cfg.defaultVaultId)
            assertEquals("Turso Notes", manifest.notebooks.single().name)
            assertEquals(1, renderer.readRecentPages(cfg.defaultVaultId).size)
            val target = manifest.notebooks.single().let { RenderTarget(it, it.notes.single()) }
            val rendered = renderer.renderPages(cfg.defaultVaultId, target, scale = 1.0)
            assertEquals(1, rendered.size)
            assertTrue(rendered.single().file.length() > 0L)

            val seedDb = createSeedWhiteboardDb(File(tempDir, "seed.db"))
            service.projector.publishBaseline(cfg.defaultVaultId, 1L, seedDb, 0L)
            service.projector.carryForwardMirrorOnEpochBump(cfg.defaultVaultId, 2L)
            assertTrue(baselinePublished)
            assertEquals(2L, carriedEpoch)
        } finally {
            service.close()
        }
    }

    @Test
    fun tailOpsPushedDuringBaselineUploadAndPublishRetryStayConsistent(@TempDir tempDir: File) = testApplication {
        val cfg = ServerConfig(
            bindHost = "127.0.0.1",
            bindPort = 8080,
            dataDir = tempDir,
            publicOrigin = "https://wb.example.test",
            mcpPat = "pat",
            adminPassword = "secret",
            hmacSecret = CryptoUtil.randomHex(32),
        )
        val service = SyncService.open(cfg)
        application {
            routing {
                installSyncRoutes(service)
            }
        }

        try {
            val setup = service.store.createSetupToken(cfg.defaultVaultId)
            val writer = InternetSyncJson.decodeFromString(
                SetupClaimResponse.serializer(),
                client.post(SyncPaths.BOOTSTRAP_CLAIM) {
                    setBody(
                        InternetSyncJson.encodeToString(
                            SetupClaimRequest.serializer(),
                            SetupClaimRequest(setup.setupId, setup.setupSecret, "Tab S9"),
                        ),
                    )
                }.bodyAsText(),
            )

            // Baseline already contains stroke s1 (drawn right after recordOutboxOps turned on).
            val page0 = firstPageId("sec-seed")
            val s1 = WbStroke("s1", "#eceef2", 4f, WbTool.LINE, listOf(WbPoint(0f, 0f), WbPoint(50f, 50f)))
            val s2 = WbStroke("s2", "#eceef2", 4f, WbTool.LINE, listOf(WbPoint(10f, 10f), WbPoint(60f, 60f)))
            val baselineFile = File(tempDir, "baseline-overlap.db")
            DriverManager.getConnection("jdbc:sqlite:${baselineFile.absolutePath}").use { conn ->
                JdbcSqlDb(conn).transaction { db ->
                    WhiteboardSchema.ensureUpToDate(db)
                    val applier = WbOpApplier(db)
                    applier.apply(WbOpPayload.UpsertNotebook("nb-seed", "Seed Notebook", updatedAt = 1000))
                    applier.apply(WbOpPayload.UpsertNote("sec-seed", "nb-seed", "Quick Notes", updatedAt = 1000))
                    applier.apply(WbOpPayload.AddStrokes(page0, listOf(s1), startZOrder = 0))
                }
            }
            val bytes = baselineFile.readBytes()
            val sha = CryptoUtil.sha256Hex(bytes)

            val declared = InternetSyncJson.decodeFromString(
                BootstrapDeclareResponse.serializer(),
                client.post(SyncPaths.BOOTSTRAP_DECLARE) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(
                        InternetSyncJson.encodeToString(
                            BootstrapDeclareRequest.serializer(),
                            BootstrapDeclareRequest(writer.writerEpoch, bytes.size.toLong(), bytes.size, 1, sha, baseSeq = 0L),
                        ),
                    )
                }.bodyAsText(),
            )
            assertEquals(
                HttpStatusCode.OK,
                client.put(SyncPaths.bootstrapChunk(declared.sessionId, 0)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(bytes)
                }.status,
            )

            // Before bootstrap/publish completes, tablet outbox pushes overlapping s1 and newly drawn s2!
            val op1Json = InternetSyncJson.encodeToString(WbOpPayload.serializer(), WbOpPayload.AddStrokes(page0, listOf(s1), startZOrder = 0))
            val op2Json = InternetSyncJson.encodeToString(WbOpPayload.serializer(), WbOpPayload.AddStrokes(page0, listOf(s2), startZOrder = 1))
            val tailResp = client.post(SyncPaths.TAIL) {
                header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                setBody(
                    InternetSyncJson.encodeToString(
                        TailAppendRequest.serializer(),
                        TailAppendRequest(
                            writerEpoch = writer.writerEpoch,
                            baseSeq = 0L,
                            ops = listOf(
                                TailAppendItem("op-s1", "add_strokes", op1Json),
                                TailAppendItem("op-s2", "add_strokes", op2Json),
                            ),
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, tailResp.status)
            assertEquals(2L, InternetSyncJson.decodeFromString(TailAppendResponse.serializer(), tailResp.bodyAsText()).headSeq)

            // Now bootstrap/publish finishes with headSeq = 0; server must keep headSeq = 2 and replay s1 (idempotent) + s2.
            val pubReq = InternetSyncJson.encodeToString(BootstrapPublishRequest.serializer(), BootstrapPublishRequest(sha, headSeq = 0L))
            assertEquals(
                HttpStatusCode.OK,
                client.post(SyncPaths.bootstrapPublish(declared.sessionId)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(pubReq)
                }.status,
            )
            // Retrying bootstrap/publish with the same sha256 is idempotent even after staging cleanup.
            assertEquals(
                HttpStatusCode.OK,
                client.post(SyncPaths.bootstrapPublish(declared.sessionId)) {
                    header(HttpHeaders.Authorization, "Bearer ${writer.deviceToken}")
                    setBody(pubReq)
                }.status,
            )

            assertEquals(2L, service.store.getVault(writer.vaultId).headSeq)
            val doc = service.projector.readDocument(writer.vaultId, "sec-seed")
            assertEquals(listOf("s1", "s2"), doc.pages.single().strokes.map { it.id })
        } finally {
            service.close()
        }
    }

    private fun createSeedWhiteboardDb(file: File): File {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            JdbcSqlDb(conn).transaction { db ->
                WhiteboardSchema.ensureUpToDate(db)
                WbOpApplier(db).apply(WbOpPayload.UpsertNotebook("nb-seed", "Seed Notebook", updatedAt = 1000))
                WbOpApplier(db).apply(WbOpPayload.UpsertNote("sec-seed", "nb-seed", "Quick Notes", updatedAt = 1000))
            }
        }
        return file
    }
}
