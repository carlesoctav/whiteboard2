package com.whiteboard2.server.mcp

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.server.configureWb2Server
import com.whiteboard2.server.oauth.OAuth2Server
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.MirrorMeta
import com.whiteboard2.server.sync.ServerConfig
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.routing.post as serverPost
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wb2McpServerTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeMirrorAccess(private val root: File) : MirrorAccess {
        val dbFile = File(root, "vaults/v1/epoch-1.sqlite").apply { parentFile.mkdirs() }
        val blobsDir = File(root, "blobs/t1").apply { mkdirs() }
        private var sourceSeq = 0L
        val createdNotebooks = mutableListOf<SourceOpEnvelope>()
        val attachedSources = mutableListOf<SourceOpEnvelope>()

        init {
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.createStatement().use { st ->
                    st.execute(WhiteboardSchema.PRAGMA_WAL)
                    st.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS)
                    WhiteboardSchema.ALL_DDL.forEach { st.execute(it) }
                }
            }
        }

        fun seedSampleData(pdfBytes: ByteArray, embeddedPngBytes: ByteArray): String {
            val pdfSha = sha256Hex(pdfBytes)
            putBlobBytes("t1", pdfSha, "application/pdf", pdfBytes)
            val imgSha = sha256Hex(embeddedPngBytes)
            putBlobBytes("t1", imgSha, "image/png", embeddedPngBytes)

            val stroke = WbStroke(
                id = "s-1",
                color = "#eceef2",
                size = 6f,
                tool = WbTool.PEN,
                points = listOf(
                    WbPoint(100f, 100f, 0.5f, 0L),
                    WbPoint(220f, 180f, 0.7f, 16L),
                    WbPoint(340f, 260f, 0.6f, 32L),
                ),
            )
            val payload = WhiteboardSchema.strokeToDbPayload(stroke)
            val now = System.currentTimeMillis()

            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.prepareStatement(
                    """
                    INSERT INTO notebooks(source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at, origin, external_notebook_id, external_synced_at, deleted_at)
                    VALUES ('local', 'nb-math', 'Linear Algebra', '#7AA2CC', '', ?, 0, ?, 'local', '', 0, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, pdfSha)
                    ps.setLong(2, now)
                    ps.executeUpdate()
                }
                c.prepareStatement(
                    """
                    INSERT INTO sources(source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order, origin, external_source_id, external_url, deleted_at)
                    VALUES ('local', 'nb-math', ?, 'strang-ch1.pdf', 'pdf', 2, 0, '0,1', 0, 'local', '', '', 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, pdfSha)
                    ps.executeUpdate()
                }
                c.prepareStatement(
                    """
                    INSERT INTO sections(source, id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at, deleted_at)
                    VALUES ('local', 'sec-eig', 'nb-math', 'Eigenvalues', 0, 1216.0, 0, ?, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setLong(1, now)
                    ps.executeUpdate()
                }
                c.prepareStatement(
                    """
                    INSERT INTO pages(source, section_id, page_index, id, background, deleted_at)
                    VALUES ('local', 'sec-eig', 0, 'page-1', ?, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, WhiteboardSchema.paperTemplateToDb(WbPaperTemplate.DOTS))
                    ps.executeUpdate()
                }
                c.prepareStatement(
                    """
                    INSERT INTO strokes(source, section_id, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at)
                    VALUES ('local', 'sec-eig', 'page-1', 's-1', 0, 'pen', '#eceef2', 6.0, ?, ?, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setBytes(1, payload.inputsBlob)
                    ps.setString(2, payload.shapePointsJson)
                    ps.executeUpdate()
                }
                c.prepareStatement(
                    """
                    INSERT INTO page_images(source, section_id, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at)
                    VALUES ('local', 'sec-eig', 'page-1', 'img-1', 50.0, 300.0, 120.0, 80.0, 0, X'', ?, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, imgSha)
                    ps.executeUpdate()
                }
                c.prepareStatement("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)").use { ps ->
                    ps.setString(1, WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
                    ps.setString(2, "nb-math")
                    ps.executeUpdate()
                    ps.setString(1, WhiteboardSchema.META_ACTIVE_SECTION_ID)
                    ps.setString(2, "sec-eig")
                    ps.executeUpdate()
                }
            }
            return pdfSha
        }

        override fun defaultVaultId(): String = "v1"

        override fun getMirrorMeta(vaultId: String): MirrorMeta = MirrorMeta(
            tenantId = "t1",
            vaultId = vaultId,
            writerDeviceId = "dev-tab",
            writerDeviceName = "Galaxy Tab",
            writerEpoch = 1L,
            syncSeq = 42L,
            sourceSeq = sourceSeq,
            lastSyncedAt = 1_735_000_000_000L,
            writerOnline = true,
        )

        override fun mirrorDbFile(vaultId: String): File = dbFile

        override fun openReadOnlyConnection(vaultId: String): Connection =
            DriverManager.getConnection("jdbc:sqlite:file:${dbFile.absolutePath}?mode=ro").also { c ->
                c.createStatement().use { it.execute("PRAGMA query_only=ON") }
            }

        override fun resolveBlobFile(tenantId: String, sha256: String): File? =
            File(blobsDir, sha256).takeIf { it.exists() }

        override fun putBlobBytes(tenantId: String, sha256: String, contentType: String, bytes: ByteArray): File =
            File(blobsDir, sha256).apply { writeBytes(bytes) }

        override fun appendCreateNotebookSourceOp(
            vaultId: String,
            notebookId: String,
            name: String,
            colorHex: String,
            origin: String,
        ): SourceOpEnvelope {
            sourceSeq += 1
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.prepareStatement(
                    """
                    INSERT INTO notebooks(source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at, origin, external_notebook_id, external_synced_at, deleted_at)
                    VALUES ('local', ?, ?, ?, '', '', 1, ?, ?, '', 0, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, notebookId)
                    ps.setString(2, name)
                    ps.setString(3, colorHex)
                    ps.setLong(4, System.currentTimeMillis())
                    ps.setString(5, origin)
                    ps.executeUpdate()
                }
            }
            return SourceOpEnvelope(
                sourceSeq = sourceSeq,
                opId = "src-$sourceSeq",
                opType = SourceOpType.CREATE_NOTEBOOK,
                notebookId = notebookId,
                name = name,
                color = colorHex,
                origin = origin,
                createdAt = System.currentTimeMillis(),
            ).also { createdNotebooks.add(it) }
        }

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
        ): SourceOpEnvelope {
            sourceSeq += 1
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.prepareStatement(
                    """
                    INSERT OR REPLACE INTO sources(source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order, origin, external_source_id, external_url, deleted_at)
                    VALUES ('local', ?, ?, ?, ?, ?, 0, '', 1, ?, ?, ?, 0)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, notebookId)
                    ps.setString(2, sha256)
                    ps.setString(3, filename)
                    ps.setString(4, kind)
                    ps.setInt(5, pageCount)
                    ps.setString(6, origin)
                    ps.setString(7, externalSourceId)
                    ps.setString(8, externalUrl)
                    ps.executeUpdate()
                }
            }
            return SourceOpEnvelope(
                sourceSeq = sourceSeq,
                opId = "src-$sourceSeq",
                opType = SourceOpType.ATTACH_SOURCE,
                notebookId = notebookId,
                sha256 = sha256,
                filename = filename,
                kind = kind,
                pageCount = pageCount,
                origin = origin,
                externalSourceId = externalSourceId,
                externalUrl = externalUrl,
                createdAt = System.currentTimeMillis(),
            ).also { attachedSources.add(it) }
        }
    }

    private fun makeSamplePdf(page1Text: String, page2Text: String): ByteArray {
        val out = ByteArrayOutputStream()
        PDDocument().use { doc ->
            val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (text in listOf(page1Text, page2Text)) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(font, 14f)
                    cs.newLineAtOffset(72f, 700f)
                    cs.showText(text)
                    cs.endText()
                }
            }
            doc.save(out)
        }
        return out.toByteArray()
    }

    private fun makeTinyPng(): ByteArray {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color.RED
        g.fillRect(0, 0, 16, 16)
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun `oauth discovery, 401 challenge, 405 on GET, PKCE flow, and all 9 MCP tools work end-to-end`(@TempDir tempDir: Path) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val dataDir = tempDir.toFile()
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val mirror = FakeMirrorAccess(dataDir)
        val pdfBytes = makeSamplePdf(
            "Chapter 1: Eigenvalues and Eigenvectors of symmetric matrices",
            "Chapter 2: Singular Value Decomposition and spectral theorem",
        )
        val pdfSha = mirror.seedSampleData(pdfBytes, makeTinyPng())

        val origin = "https://wb.example.test"
        val renderer = Wb2Renderer(mirror, cacheDir)
        val sourceInspector = SourceInspector(cacheDir)
        val oauth = OAuth2Server(
            dataDir = dataDir,
            publicOrigin = origin,
            adminPassword = "owner-secret-passphrase",
            mcpPat = "pat-test-secret",
            hmacSecret = "0123456789abcdef0123456789abcdef",
            defaultTenantId = "t1",
            defaultVaultId = "v1",
        )
        val mcpServer = Wb2McpServer(mirror, renderer, sourceInspector, oauth)

        application {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
            install(CORS) {
                anyHost()
                allowMethod(HttpMethod.Post)
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Delete)
                allowMethod(HttpMethod.Options)
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
                allowHeader("Mcp-Session-Id")
                allowHeader("MCP-Protocol-Version")
                exposeHeader("Mcp-Session-Id")
            }
            routing {
                oauth.installRoutes(this)
                mcpServer.installRoutes(this)
            }
        }

        // 1. OAuth RFC 9728 + RFC 8414 discovery
        val prmResp = client.get("/.well-known/oauth-protected-resource")
        assertEquals(HttpStatusCode.OK, prmResp.status)
        val prmJson = json.parseToJsonElement(prmResp.bodyAsText()).jsonObject
        assertEquals("$origin/mcp", prmJson["resource"]!!.jsonPrimitive.content)

        val asResp = client.get("/.well-known/oauth-authorization-server")
        assertEquals(HttpStatusCode.OK, asResp.status)
        assertTrue(asResp.bodyAsText().contains("\"client_id_metadata_document_supported\":true"))

        // 2. Unauthenticated POST /mcp returns 401 with WWW-Authenticate RFC 9728 header
        val unauthResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthResp.status)
        val wwwAuth = unauthResp.headers[HttpHeaders.WWWAuthenticate]
        assertNotNull(wwwAuth)
        assertTrue(wwwAuth.contains("oauth-protected-resource"))

        // 3. Full OAuth 2.1 DCR + PKCE S256 authorize + token exchange
        val dcrResp = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"Gemini Test","redirect_uris":["https://oauth-redirect.googleusercontent.com/r/wb2-test"]}""")
        }
        assertEquals(HttpStatusCode.Created, dcrResp.status)
        val clientId = json.parseToJsonElement(dcrResp.bodyAsText()).jsonObject["client_id"]!!.jsonPrimitive.content

        val verifier = "a".repeat(64)
        val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val redirectUri = "https://oauth-redirect.googleusercontent.com/r/wb2-test"

        val noRedirectClient = createClient { followRedirects = false }
        val authPost = noRedirectClient.submitForm(
            url = "/oauth/authorize",
            formParameters = Parameters.build {
                append("client_id", clientId)
                append("redirect_uri", redirectUri)
                append("code_challenge", challenge)
                append("state", "st123")
                append("scope", "wb:read wb:sources")
                append("resource", "$origin/mcp")
                append("passphrase", "owner-secret-passphrase")
                append("action", "allow")
            },
        )
        assertEquals(HttpStatusCode.Found, authPost.status)
        val location = authPost.headers[HttpHeaders.Location]!!
        val authCode = Regex("code=([^&]+)").find(location)!!.groupValues[1]

        val tokenResp = client.submitForm(
            url = "/oauth/token",
            formParameters = Parameters.build {
                append("grant_type", "authorization_code")
                append("code", authCode)
                append("client_id", clientId)
                append("redirect_uri", redirectUri)
                append("code_verifier", verifier)
                append("resource", "$origin/mcp")
            },
        )
        assertEquals(HttpStatusCode.OK, tokenResp.status)
        val oauthToken = json.parseToJsonElement(tokenResp.bodyAsText()).jsonObject["access_token"]!!.jsonPrimitive.content

        // 4. GET /mcp returns 405 Method Not Allowed (never 404)
        val getMcp = client.get("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $oauthToken")
        }
        assertEquals(HttpStatusCode.MethodNotAllowed, getMcp.status)

        suspend fun mcpRpc(id: Int, method: String, paramsJson: String, bearer: String = oauthToken): JsonObject {
            val resp = client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer $bearer")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$paramsJson}""")
            }
            assertEquals(HttpStatusCode.OK, resp.status, "RPC $method failed: ${resp.bodyAsText()}")
            return json.parseToJsonElement(resp.bodyAsText()).jsonObject
        }

        // 5. tools/list exposes exact 9 Notebook + Source tools (NO search tool!)
        val listTools = mcpRpc(1, "tools/list", "{}")
        val toolNames = listTools["result"]!!.jsonObject["tools"]!!.jsonArray.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }.toSet()
        assertEquals(
            setOf(
                "wb_context",
                "wb_list_notebooks",
                "wb_get_notebook",
                "wb_create_notebook",
                "wb_render_page",
                "wb_list_sources",
                "wb_get_source",
                "wb_read_source_pages",
                "wb_add_source",
            ),
            toolNames,
        )
        assertFalse("wb_search_pdf" in toolNames)
        assertFalse("wb_search_source" in toolNames)

        // 6. wb_context using static PAT
        val ctxResp = mcpRpc(2, "tools/call", """{"name":"wb_context","arguments":{}}""", bearer = "pat-test-secret")
        val ctxPayload = json.parseToJsonElement(
            ctxResp["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("Galaxy Tab", ctxPayload["mirror"]!!.jsonObject["writerDeviceName"]!!.jsonPrimitive.content)
        assertEquals(1, ctxPayload["recent_pages"]!!.jsonArray.size)
        assertEquals("strang-ch1.pdf", ctxPayload["active_source"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        // 7. wb_get_notebook returns full section + page breakdown and attached sources
        val getNbResp = mcpRpc(3, "tools/call", """{"name":"wb_get_notebook","arguments":{"notebook":"Linear Algebra"}}""")
        val getNbPayload = json.parseToJsonElement(
            getNbResp["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        val nbObj = getNbPayload["notebook"]!!.jsonObject
        assertEquals("nb-math", nbObj["id"]!!.jsonPrimitive.content)
        val secObj = nbObj["sections"]!!.jsonArray[0].jsonObject
        assertEquals("Eigenvalues", secObj["name"]!!.jsonPrimitive.content)
        assertEquals(1, secObj["active_page"]!!.jsonPrimitive.int)
        assertEquals(1, secObj["pages"]!!.jsonArray[0].jsonObject["stroke_count"]!!.jsonPrimitive.int)
        assertEquals("strang-ch1.pdf", nbObj["sources"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)

        // 8. wb_render_page -> ImageContent PNG + signed /media URL + disk cache hit on 2nd call
        val render1 = mcpRpc(4, "tools/call", """{"name":"wb_render_page","arguments":{"theme":"dark","scale":1.0}}""")
        val renderContent = render1["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, renderContent.size)
        val renderMeta1 = json.parseToJsonElement(renderContent[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        val pageMeta1 = renderMeta1["pages"]!!.jsonArray[0].jsonObject
        assertEquals(false, pageMeta1["cache_hit"]!!.jsonPrimitive.boolean)
        val imgBlock = renderContent[1].jsonObject
        assertEquals("image", imgBlock["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", imgBlock["mimeType"]!!.jsonPrimitive.content)
        val pngBytes = Base64.decode(imgBlock["data"]!!.jsonPrimitive.content)
        assertTrue(pngBytes.size > 1000 && pngBytes[0] == 0x89.toByte() && pngBytes[1] == 0x50.toByte())

        // Signed /media URL works
        val mediaUrl = pageMeta1["media_url"]!!.jsonPrimitive.content
        val mediaPath = mediaUrl.removePrefix(origin)
        val mediaResp = client.get(mediaPath)
        assertEquals(HttpStatusCode.OK, mediaResp.status)
        assertEquals(pngBytes.size, mediaResp.readRawBytes().size)

        // Second render hits cache
        val render2 = mcpRpc(5, "tools/call", """{"name":"wb_render_page","arguments":{"theme":"dark","scale":1.0}}""")
        val renderMeta2 = json.parseToJsonElement(
            render2["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals(true, renderMeta2["pages"]!!.jsonArray[0].jsonObject["cache_hit"]!!.jsonPrimitive.boolean)

        // 9. wb_get_source with pages + mode=both + wb_read_source_pages
        val getSrc = mcpRpc(6, "tools/call", """{"name":"wb_get_source","arguments":{"pages":"1","mode":"both","dpi":100}}""")
        val getSrcContent = getSrc["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, getSrcContent.size)
        val getSrcJson = json.parseToJsonElement(getSrcContent[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals(pdfSha, getSrcJson["sha256"]!!.jsonPrimitive.content)
        assertEquals("pdf", getSrcJson["kind"]!!.jsonPrimitive.content)
        assertTrue(getSrcJson["pages"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Eigenvalues"))
        assertEquals("image", getSrcContent[1].jsonObject["type"]!!.jsonPrimitive.content)

        val readSrc = mcpRpc(7, "tools/call", """{"name":"wb_read_source_pages","arguments":{"source":"strang-ch1.pdf","pages":"2","mode":"text"}}""")
        val readSrcJson = json.parseToJsonElement(
            readSrc["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertTrue(readSrcJson["pages"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Singular Value"))

        // 10. wb_create_notebook + wb_add_source + wb_list_sources
        val createNb = mcpRpc(8, "tools/call", """{"name":"wb_create_notebook","arguments":{"name":"Physics","color":"#34D399"}}""")
        val createdNbJson = json.parseToJsonElement(
            createNb["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        val physicsId = createdNbJson["notebook_id"]!!.jsonPrimitive.content
        assertEquals(1, mirror.createdNotebooks.size)

        val newPdfB64 = Base64.encode(makeSamplePdf("Quantum mechanics page one", "Schrodinger equation page two"))
        val addSrc = mcpRpc(
            9,
            "tools/call",
            """{"name":"wb_add_source","arguments":{"notebook":"$physicsId","filename":"qm.pdf","base64_pdf":"$newPdfB64"}}""",
        )
        val addSrcJson = json.parseToJsonElement(
            addSrc["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals(2, addSrcJson["page_count"]!!.jsonPrimitive.int)
        assertEquals(1, mirror.attachedSources.size)

        val listSources = mcpRpc(10, "tools/call", """{"name":"wb_list_sources","arguments":{"notebook":"Physics"}}""")
        val sourcesJson = json.parseToJsonElement(
            listSources["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("qm.pdf", sourcesJson["sources"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)

        // HTTP endpoint rejects local_path
        val localPathAttempt = mcpRpc(
            11,
            "tools/call",
            """{"name":"wb_add_source","arguments":{"notebook":"$physicsId","filename":"evil.pdf","local_path":"/etc/passwd"}}""",
        )
        assertEquals(true, localPathAttempt["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)

        mcpServer.close()
        oauth.close()
    }

    @Test
    fun `registerWb2McpTools supports beforeReadSync sync_warning, outputFileBuilder, and local_path`(@TempDir tempDir: Path) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val dataDir = tempDir.toFile()
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val renderOutDir = File(dataDir, "renders").apply { mkdirs() }
        val mirror = FakeMirrorAccess(dataDir)
        mirror.seedSampleData(makeSamplePdf("Local page one", "Local page two"), makeTinyPng())

        val renderer = Wb2Renderer(mirror, cacheDir)
        val sourceInspector = SourceInspector(cacheDir)
        val fetchClient = createMcpFetchClient()
        var syncCallCount = 0

        val transportConfig = StreamableHttpServerTransport.Configuration(
            enableJsonResponse = true,
            enableDnsRebindingProtection = false,
        )

        application {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
            routing {
                serverPost("/stdio-sim") {
                    val transport = StreamableHttpServerTransport(transportConfig).apply {
                        setSessionIdGenerator(null)
                    }
                    val server = Server(
                        serverInfo = Implementation(name = "wb2-stdio-test", version = "1.0.0"),
                        options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
                    ).apply {
                        registerWb2McpTools(
                            vaultId = "v1",
                            mirrorAccess = mirror,
                            renderer = renderer,
                            sourceInspector = sourceInspector,
                            fetchClient = fetchClient,
                            outputFileBuilder = { src, filename ->
                                File(renderOutDir, filename).also { src.copyTo(it, overwrite = true) }
                            },
                            beforeReadSync = {
                                syncCallCount += 1
                                "incremental sync timed out (offline); showing cached mirror"
                            },
                            allowLocalPaths = true,
                        )
                    }
                    val session = server.createSession(transport)
                    try {
                        transport.handlePostRequest(null, call)
                    } finally {
                        runCatching { session.close() }
                        runCatching { transport.close() }
                    }
                }
            }
        }

        suspend fun rpc(id: Int, method: String, paramsJson: String): JsonObject {
            val resp = client.post("/stdio-sim") {
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$paramsJson}""")
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            return json.parseToJsonElement(resp.bodyAsText()).jsonObject
        }

        // Read tool returns cached data + sync_warning without failing
        val ctx = rpc(1, "tools/call", """{"name":"wb_context","arguments":{}}""")
        val ctxRes = ctx["result"]!!.jsonObject
        assertTrue(ctxRes["isError"]?.jsonPrimitive?.booleanOrNull != true)
        val ctxJson = json.parseToJsonElement(ctxRes["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals("incremental sync timed out (offline); showing cached mirror", ctxJson["sync_warning"]!!.jsonPrimitive.content)
        assertEquals(1, ctxJson["recent_pages"]!!.jsonArray.size)

        // wb_render_page returns sync_warning + local file_path + inline PNG
        val render = rpc(2, "tools/call", """{"name":"wb_render_page","arguments":{"scale":1.0}}""")
        val renderContent = render["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, renderContent.size)
        val renderMeta = json.parseToJsonElement(renderContent[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals("incremental sync timed out (offline); showing cached mirror", renderMeta["sync_warning"]!!.jsonPrimitive.content)
        val savedPath = renderMeta["pages"]!!.jsonArray[0].jsonObject["file_path"]!!.jsonPrimitive.content
        assertTrue(File(savedPath).isFile)
        assertEquals("image", renderContent[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(2, syncCallCount)

        // wb_add_source accepts local_path (defaults filename to basename)
        val localPdf = File(dataDir, "slides-week3.pdf").apply {
            writeBytes(makeSamplePdf("Week 3 slide 1", "Week 3 slide 2"))
        }
        val addLocal = rpc(
            3,
            "tools/call",
            """{"name":"wb_add_source","arguments":{"notebook":"Linear Algebra","local_path":"${localPdf.absolutePath}"}}""",
        )
        val addLocalRes = addLocal["result"]!!.jsonObject
        assertTrue(addLocalRes["isError"]?.jsonPrimitive?.booleanOrNull != true)
        val addLocalJson = json.parseToJsonElement(addLocalRes["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals("slides-week3.pdf", addLocalJson["filename"]!!.jsonPrimitive.content)
        assertEquals(2, addLocalJson["page_count"]!!.jsonPrimitive.int)
        assertEquals(1, mirror.attachedSources.size)

        fetchClient.close()
    }

    @Test
    fun `full Main configureWb2Server wiring works with real SyncService and Whiteboard2Projector`(@TempDir tempDir: Path) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val dataDir = tempDir.toFile()
        val origin = "https://wb.example.test"
        val config = ServerConfig(
            bindHost = "127.0.0.1",
            bindPort = 8080,
            dataDir = dataDir,
            publicOrigin = origin,
            mcpPat = "integration-pat",
            adminPassword = "pass",
            hmacSecret = "fedcba9876543210fedcba9876543210",
        )
        val syncService = SyncService.open(config)
        val renderer = Wb2Renderer(syncService.mirrorAccess, config.cacheDir)
        val sourceInspector = SourceInspector(config.cacheDir)
        val oauth = OAuth2Server(
            dataDir = config.dataDir,
            publicOrigin = config.publicOrigin,
            adminPassword = config.adminPassword,
            mcpPat = config.mcpPat,
            hmacSecret = config.hmacSecret,
            defaultTenantId = config.defaultTenantId,
            defaultVaultId = config.defaultVaultId,
        )
        val mcpServer = Wb2McpServer(syncService.mirrorAccess, renderer, sourceInspector, oauth)

        application {
            configureWb2Server(syncService, oauth, mcpServer)
        }

        val health = client.get("/healthz")
        assertEquals(HttpStatusCode.OK, health.status)
        assertTrue(health.bodyAsText().contains("\"status\":\"ok\""))

        // Empty mirror before any device bootstrap returns clean empty wb_context
        val emptyCtx = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer integration-pat")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"wb_context","arguments":{}}}""")
        }
        assertEquals(HttpStatusCode.OK, emptyCtx.status)
        val emptyPayload = json.parseToJsonElement(
            json.parseToJsonElement(emptyCtx.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals(0, emptyPayload["recent_pages"]!!.jsonArray.size)

        // Create notebook + attach source through real Whiteboard2Projector + LocalFsBlobStore
        val createResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer integration-pat")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"wb_create_notebook","arguments":{"name":"Calculus","color":"#7AA2CC"}}}""")
        }
        assertEquals(HttpStatusCode.OK, createResp.status)
        val nbId = json.parseToJsonElement(
            json.parseToJsonElement(createResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject["notebook_id"]!!.jsonPrimitive.content

        val b64 = Base64.encode(makeSamplePdf("Integrals and derivatives", "Fundamental theorem of calculus"))
        val attachResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer integration-pat")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"wb_add_source","arguments":{"notebook":"$nbId","filename":"calc.pdf","base64_pdf":"$b64"}}}""")
        }
        assertEquals(HttpStatusCode.OK, attachResp.status)
        val attachJson = json.parseToJsonElement(
            json.parseToJsonElement(attachResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals(2, attachJson["page_count"]!!.jsonPrimitive.int)

        val dlPath = attachJson["download_url"]!!.jsonPrimitive.content.removePrefix(origin)
        val dlResp = client.get(dlPath)
        assertEquals(HttpStatusCode.OK, dlResp.status)
        assertTrue(dlResp.readRawBytes().copyOfRange(0, 5).decodeToString() == "%PDF-")

        mcpServer.close()
        oauth.close()
        syncService.close()
    }

    @Test
    fun `oauth client_secret verification rejects wrong secret with 401 and accepts valid secret via post and basic`(@TempDir tempDir: Path) = testApplication {
        val origin = "https://wb.example.test"
        val oauth = OAuth2Server(
            dataDir = tempDir.toFile(),
            publicOrigin = origin,
            adminPassword = "owner-pass",
            mcpPat = "",
            hmacSecret = "0123456789abcdef0123456789abcdef",
            defaultTenantId = "t1",
            defaultVaultId = "v1",
        )
        application {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
            routing { oauth.installRoutes(this) }
        }

        val dcrResp = client.post("/oauth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"client_name":"Confidential Client","redirect_uris":["https://oauth-redirect.googleusercontent.com/r/conf"],"token_endpoint_auth_method":"client_secret_post"}""")
        }
        assertEquals(HttpStatusCode.Created, dcrResp.status)
        val dcrJson = json.parseToJsonElement(dcrResp.bodyAsText()).jsonObject
        val clientId = dcrJson["client_id"]!!.jsonPrimitive.content
        val clientSecret = dcrJson["client_secret"]!!.jsonPrimitive.content
        assertTrue(clientSecret.startsWith("wb2s_"))

        val redirectUri = "https://oauth-redirect.googleusercontent.com/r/conf"
        val verifier = "v".repeat(64)
        val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val noRedirect = createClient { followRedirects = false }

        suspend fun issueCode(): String {
            val authResp = noRedirect.submitForm(
                url = "/oauth/authorize",
                formParameters = Parameters.build {
                    append("client_id", clientId)
                    append("redirect_uri", redirectUri)
                    append("code_challenge", challenge)
                    append("scope", "wb:read")
                    append("resource", "$origin/mcp")
                    append("passphrase", "owner-pass")
                    append("action", "allow")
                },
            )
            assertEquals(HttpStatusCode.Found, authResp.status)
            return Regex("code=([^&]+)").find(authResp.headers[HttpHeaders.Location]!!)!!.groupValues[1]
        }

        // Wrong secret -> 401 invalid_client (code is NOT consumed before secret check!)
        val code1 = issueCode()
        val badSecretResp = client.submitForm(
            url = "/oauth/token",
            formParameters = Parameters.build {
                append("grant_type", "authorization_code")
                append("code", code1)
                append("client_id", clientId)
                append("client_secret", "wrong-secret")
                append("redirect_uri", redirectUri)
                append("code_verifier", verifier)
                append("resource", "$origin/mcp")
            },
        )
        assertEquals(HttpStatusCode.Unauthorized, badSecretResp.status)
        assertEquals("invalid_client", json.parseToJsonElement(badSecretResp.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content)

        // Valid secret in form body -> 200 OK
        val goodPostResp = client.submitForm(
            url = "/oauth/token",
            formParameters = Parameters.build {
                append("grant_type", "authorization_code")
                append("code", code1)
                append("client_id", clientId)
                append("client_secret", clientSecret)
                append("redirect_uri", redirectUri)
                append("code_verifier", verifier)
                append("resource", "$origin/mcp")
            },
        )
        assertEquals(HttpStatusCode.OK, goodPostResp.status)
        val refreshToken = json.parseToJsonElement(goodPostResp.bodyAsText()).jsonObject["refresh_token"]!!.jsonPrimitive.content

        // Refresh with wrong Basic secret -> 401 invalid_client
        val badBasic = Base64.encode("$clientId:nope".toByteArray(StandardCharsets.UTF_8))
        val badRefresh = client.submitForm(
            url = "/oauth/token",
            formParameters = Parameters.build {
                append("grant_type", "refresh_token")
                append("refresh_token", refreshToken)
            },
        ) {
            header(HttpHeaders.Authorization, "Basic $badBasic")
        }
        assertEquals(HttpStatusCode.Unauthorized, badRefresh.status)

        // Refresh with valid Basic secret -> 200 OK
        val goodBasic = Base64.encode("$clientId:$clientSecret".toByteArray(StandardCharsets.UTF_8))
        val goodRefresh = client.submitForm(
            url = "/oauth/token",
            formParameters = Parameters.build {
                append("grant_type", "refresh_token")
                append("refresh_token", refreshToken)
            },
        ) {
            header(HttpHeaders.Authorization, "Basic $goodBasic")
        }
        assertEquals(HttpStatusCode.OK, goodRefresh.status)

        oauth.close()
    }

    @Test
    fun `ssrf guard blocks loopback, metadata, CGNAT, and private URLs in wb_add_source`(@TempDir tempDir: Path) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val dataDir = tempDir.toFile()
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val mirror = FakeMirrorAccess(dataDir)
        mirror.seedSampleData(makeSamplePdf("Page 1", "Page 2"), makeTinyPng())

        val renderer = Wb2Renderer(mirror, cacheDir)
        val sourceInspector = SourceInspector(cacheDir)
        val oauth = OAuth2Server(
            dataDir = dataDir,
            publicOrigin = "https://wb.example.test",
            adminPassword = "pass",
            mcpPat = "ssrf-pat",
            hmacSecret = "0123456789abcdef0123456789abcdef",
            defaultTenantId = "t1",
            defaultVaultId = "v1",
        )
        val mcpServer = Wb2McpServer(mirror, renderer, sourceInspector, oauth)

        application {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
            routing {
                oauth.installRoutes(this)
                mcpServer.installRoutes(this)
            }
        }

        for (blockedUrl in listOf(
            "http://127.0.0.1:8080/healthz",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/secret.pdf",
            "http://100.64.0.1/internal.pdf",
            "http://[::1]/local.pdf",
            "http://[fc00::1]/ula.pdf",
        )) {
            val resp = client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer ssrf-pat")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"wb_add_source","arguments":{"notebook":"nb-math","filename":"evil.pdf","url":"$blockedUrl"}}}""",
                )
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val result = json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
            assertEquals(true, result["isError"]!!.jsonPrimitive.boolean, "Expected SSRF rejection for $blockedUrl")
            val msg = result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(msg.contains("Blocked private or non-public address"), "Unexpected error for $blockedUrl: $msg")
        }

        mcpServer.close()
        oauth.close()
    }

    @Test
    fun `multi-tenant principal vaultId routing and multi-page wb_render_page format=pdf`(@TempDir tempDir: Path) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val dataDir = tempDir.toFile()
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }
        val vaultADir = File(dataDir, "vault-a").apply { mkdirs() }
        val vaultBDir = File(dataDir, "vault-b").apply { mkdirs() }
        val mirrorA = FakeMirrorAccess(vaultADir).apply {
            seedSampleData(makeSamplePdf("Vault A p1", "Vault A p2"), makeTinyPng())
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.prepareStatement(
                    """
                    INSERT INTO pages(source, section_id, page_index, id, background, deleted_at)
                    VALUES ('local', 'sec-eig', 1, 'page-2', 'grid', 0)
                    """.trimIndent(),
                ).use { it.executeUpdate() }
            }
        }
        val mirrorB = FakeMirrorAccess(vaultBDir).apply {
            seedSampleData(makeSamplePdf("Vault B p1", "Vault B p2"), makeTinyPng())
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { c ->
                c.prepareStatement("UPDATE notebooks SET name = 'Vault B Organic Chem' WHERE id = 'nb-math'").use { it.executeUpdate() }
            }
        }

        val multiMirror = object : MirrorAccess {
            private fun pick(vaultId: String): FakeMirrorAccess = when (vaultId) {
                "vault-a" -> mirrorA
                "vault-b" -> mirrorB
                else -> throw IllegalArgumentException("Unknown vaultId=$vaultId")
            }
            override fun defaultVaultId(): String = error("Tools must use principal.vaultId, never defaultVaultId()")
            override fun getMirrorMeta(vaultId: String): MirrorMeta = pick(vaultId).getMirrorMeta(vaultId).copy(
                tenantId = "tenant-$vaultId",
                vaultId = vaultId,
                writerDeviceName = "Device-$vaultId",
            )
            override fun mirrorDbFile(vaultId: String): File = pick(vaultId).mirrorDbFile(vaultId)
            override fun openReadOnlyConnection(vaultId: String): Connection = pick(vaultId).openReadOnlyConnection(vaultId)
            override fun resolveBlobFile(tenantId: String, sha256: String): File? =
                if (tenantId == "tenant-vault-a") mirrorA.resolveBlobFile(tenantId, sha256) else mirrorB.resolveBlobFile(tenantId, sha256)
            override fun putBlobBytes(tenantId: String, sha256: String, contentType: String, bytes: ByteArray): File =
                if (tenantId == "tenant-vault-a") mirrorA.putBlobBytes(tenantId, sha256, contentType, bytes) else mirrorB.putBlobBytes(tenantId, sha256, contentType, bytes)
            override fun appendCreateNotebookSourceOp(
                vaultId: String,
                notebookId: String,
                name: String,
                colorHex: String,
                origin: String,
            ): SourceOpEnvelope = pick(vaultId).appendCreateNotebookSourceOp(vaultId, notebookId, name, colorHex, origin)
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
            ): SourceOpEnvelope = pick(vaultId).appendAttachSourceOp(
                vaultId,
                notebookId,
                sha256,
                filename,
                pageCount,
                kind,
                origin,
                externalSourceId,
                externalUrl,
            )
        }

        val renderer = Wb2Renderer(multiMirror, cacheDir)
        val sourceInspector = SourceInspector(cacheDir)
        val oauth = OAuth2Server(
            dataDir = dataDir,
            publicOrigin = "https://saas.example.test",
            adminPassword = "pass",
            mcpPat = "",
            hmacSecret = "0123456789abcdef0123456789abcdef",
        )
        val mcpServer = Wb2McpServer(multiMirror, renderer, sourceInspector, oauth)

        application {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
            routing {
                oauth.installRoutes(this)
                mcpServer.installRoutes(this)
            }
        }

        val tokenA = oauth.mintAccessToken(clientId = "c1", subject = "alice", tenantId = "tenant-vault-a", vaultId = "vault-a")
        val tokenB = oauth.mintAccessToken(clientId = "c2", subject = "bob", tenantId = "tenant-vault-b", vaultId = "vault-b")

        // Token B sees Vault B's notebook (never calls defaultVaultId())
        val listB = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $tokenB")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"wb_list_notebooks","arguments":{}}}""")
        }
        assertEquals(HttpStatusCode.OK, listB.status)
        val listBJson = json.parseToJsonElement(
            json.parseToJsonElement(listB.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        ).jsonObject
        assertEquals("Device-vault-b", listBJson["mirror"]!!.jsonObject["writerDeviceName"]!!.jsonPrimitive.content)
        assertEquals("Vault B Organic Chem", listBJson["notebooks"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)

        // Token A renders all 2 pages of Vault A into a single combined PDF
        val pdfResp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $tokenA")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"wb_render_page","arguments":{"page":"all","format":"pdf","scale":1.0}}}""")
        }
        assertEquals(HttpStatusCode.OK, pdfResp.status)
        val content = json.parseToJsonElement(pdfResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, content.size)
        val metaJson = json.parseToJsonElement(content[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        assertEquals(2, metaJson["pdf"]!!.jsonObject["page_count"]!!.jsonPrimitive.int)
        val embedded = content[1].jsonObject["resource"]!!.jsonObject
        assertEquals("application/pdf", embedded["mimeType"]!!.jsonPrimitive.content)
        val pdfBytes = Base64.decode(embedded["blob"]!!.jsonPrimitive.content)
        assertEquals("%PDF-", pdfBytes.copyOfRange(0, 5).decodeToString())
        assertEquals(2, sourceInspector.countPages(pdfBytes))

        mcpServer.close()
        oauth.close()
    }
}
