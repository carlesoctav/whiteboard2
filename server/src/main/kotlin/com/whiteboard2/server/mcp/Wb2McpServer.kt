package com.whiteboard2.server.mcp

import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.oauth.McpAuthenticator
import com.whiteboard2.server.oauth.McpPrincipal
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.MirrorMeta
import com.whiteboard2.sync.wire.MAX_BLOB_BYTES
import com.whiteboard2.sync.wire.SourceOpEnvelope
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import kotlin.io.encoding.Base64

private val mcpJson = Json { prettyPrint = false; encodeDefaults = true }

fun createMcpFetchClient(): HttpClient = HttpClient(CIO) { followRedirects = false }

fun Server.registerWb2McpTools(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    sourceInspector: SourceInspector,
    fetchClient: HttpClient,
    mediaUrlSigner: ((file: File, contentType: String, filename: String) -> String)? = null,
    outputFileBuilder: ((file: File, filename: String) -> File)? = null,
    beforeReadSync: (suspend () -> String?)? = null,
    allowLocalPaths: Boolean = false,
    onCreateNotebook: (suspend (vaultId: String, notebookId: String, name: String, colorHex: String) -> SourceOpEnvelope)? = null,
    onAttachSource: (suspend (
        vaultId: String,
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String,
        bytes: ByteArray,
        externalUrl: String,
    ) -> Pair<SourceOpEnvelope, File?>)? = null,
) {
    val readOnly = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)
    val writeSource = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = false)

    fun sourceSummaryJson(
        meta: MirrorMeta,
        nb: Notebook,
        source: Source,
        includeDownloadUrl: Boolean = false,
    ): JsonObject {
        val blob = mirrorAccess.resolveBlobFile(meta.tenantId, source.sha256)
        val synced = blob != null && blob.exists()
        return buildJsonObject {
            put("notebook_id", nb.id)
            put("notebook_name", nb.name)
            put("sha256", source.sha256)
            put("name", source.name)
            put("kind", source.kind)
            put("origin", source.origin)
            put("page_count", source.pageCount)
            put("last_page", source.lastPage + 1)
            put("recent_pages", buildJsonArray { source.recentPages.forEach { add(JsonPrimitive(it + 1)) } })
            put("is_active", nb.activeSourceSha256 == source.sha256)
            put("synced", synced)
            if (includeDownloadUrl && synced && mediaUrlSigner != null) {
                put("download_url", mediaUrlSigner(blob, "application/pdf", source.name))
            }
            if (allowLocalPaths && synced) {
                put("file_path", blob.absolutePath)
            }
        }
    }

    fun resolveSource(
        meta: MirrorMeta,
        notebookOpt: String?,
        sourceOpt: String?,
    ): Triple<Notebook, Source, File?> {
        val manifest = renderer.readManifest(vaultId)
        val candidateNotebooks = if (notebookOpt != null) {
            val found = manifest.notebooks.firstOrNull {
                it.id == notebookOpt || it.name.equals(notebookOpt, ignoreCase = true)
            } ?: throw IllegalArgumentException("Notebook not found: $notebookOpt")
            listOf(found)
        } else {
            manifest.notebooks.sortedByDescending { it.id == manifest.activeNotebookId }
        }

        val match: Pair<Notebook, Source> = if (sourceOpt != null) {
            candidateNotebooks.asSequence()
                .flatMap { nb -> nb.pdfSources.asSequence().map { nb to it } }
                .firstOrNull { (_, src) ->
                    src.sha256.equals(sourceOpt, ignoreCase = true) ||
                        src.name.equals(sourceOpt, ignoreCase = true) ||
                        src.name.contains(sourceOpt, ignoreCase = true)
                } ?: throw IllegalArgumentException("Source not found: $sourceOpt")
        } else {
            val nb = candidateNotebooks.firstOrNull()
                ?: throw IllegalStateException("No notebooks available")
            val active = nb.activeSource
                ?: throw IllegalArgumentException("Notebook '${nb.name}' has no attached sources")
            nb to active
        }
        val blobFile = mirrorAccess.resolveBlobFile(meta.tenantId, match.second.sha256)
        return Triple(match.first, match.second, blobFile)
    }

    suspend fun runBeforeReadSync(): String? = beforeReadSync?.invoke()?.takeIf { it.isNotBlank() }

    // 1. wb_context (Notebook)
    addTool(
        name = "wb_context",
        description = "Get recent Whiteboard2 activity: active notebook/section/page, recently updated pages, and attached sources with recent page numbers.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("limit") { put("type", "integer"); put("description", "Max recent pages (1-50, default 5)") }
                putJsonObject("include_sources") { put("type", "boolean"); put("description", "Include active and other sources (default true)") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val limit = args.optInt("limit") ?: 5
            val includeSources = args.optBool("include_sources") ?: true
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val manifest = renderer.readManifest(vaultId)
            val recentPages = renderer.readRecentPages(vaultId, limit)

            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("active_notebook_id", manifest.activeNotebookId)
                put("active_section_id", manifest.activeSectionId)
                put("recent_pages", buildJsonArray {
                    for (p in recentPages) {
                        add(buildJsonObject {
                            put("notebook_id", p.notebookId)
                            put("notebook_name", p.notebookName)
                            put("section_id", p.sectionId)
                            put("section_name", p.sectionName)
                            put("page_id", p.pageId)
                            put("page_number", p.pageNumber)
                            put("stroke_count", p.strokeCount)
                            put("image_count", p.imageCount)
                            put("is_active", p.isActive)
                            put("updated_at", p.updatedAt)
                        })
                    }
                })
                if (includeSources) {
                    val activeNb = manifest.notebooks.firstOrNull { it.id == manifest.activeNotebookId }
                    val activeSrc = activeNb?.activeSource
                    if (activeNb != null && activeSrc != null) {
                        put("active_source", sourceSummaryJson(meta, activeNb, activeSrc))
                    }
                    put("other_sources", buildJsonArray {
                        manifest.notebooks
                            .sortedByDescending { it.id == manifest.activeNotebookId }
                            .flatMap { nb -> nb.pdfSources.map { nb to it } }
                            .filter { (nb, src) -> !(nb.id == activeNb?.id && src.sha256 == activeSrc?.sha256) }
                            .forEach { (nb, src) -> add(sourceSummaryJson(meta, nb, src)) }
                    })
                }
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }

    // 2. wb_list_notebooks (Notebook)
    addTool(
        name = "wb_list_notebooks",
        description = "List all synced Whiteboard2 notebooks, their sections, page counts, active markers, and attached sources.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("include_sections") { put("type", "boolean"); put("description", "Include sections list (default true)") }
                putJsonObject("include_sources") { put("type", "boolean"); put("description", "Include attached sources (default true)") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val includeSections = args.optBool("include_sections") ?: true
            val includeSources = args.optBool("include_sources") ?: true
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val manifest = renderer.readManifest(vaultId)

            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("active_notebook_id", manifest.activeNotebookId)
                put("active_section_id", manifest.activeSectionId)
                put("notebooks", buildJsonArray {
                    for (nb in manifest.notebooks) {
                        add(buildJsonObject {
                            put("id", nb.id)
                            put("name", nb.name)
                            put("color", nb.color)
                            put("origin", nb.origin)
                            put("active_source_sha256", nb.activeSourceSha256)
                            put("is_active", nb.id == manifest.activeNotebookId)
                            put("updated_at", nb.updatedAt)
                            if (includeSections) {
                                put("sections", buildJsonArray {
                                    for (sec in nb.sections) {
                                        add(buildJsonObject {
                                            put("id", sec.id)
                                            put("name", sec.name)
                                            put("page_count", sec.pageCount)
                                            if (sec.tag.isNotBlank()) put("tag", sec.tag)
                                            put("is_active", sec.id == manifest.activeSectionId)
                                            put("updated_at", sec.updatedAt)
                                        })
                                    }
                                })
                            }
                            if (includeSources) {
                                put("sources", buildJsonArray {
                                    for (src in nb.pdfSources) {
                                        add(sourceSummaryJson(meta, nb, src))
                                    }
                                })
                            }
                        })
                    }
                })
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }

    // 3. wb_get_notebook (Notebook)
    addTool(
        name = "wb_get_notebook",
        description = "Get full details for a single Whiteboard2 notebook (default: active): sections with per-page stroke/image counts, and attached sources.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("notebook") { put("type", "string"); put("description", "Notebook ID or name (default: active)") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val notebookOpt = args.optString("notebook")
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val manifest = renderer.readManifest(vaultId)
            if (manifest.notebooks.isEmpty()) {
                throw IllegalStateException("Mirror database has no notebooks yet.")
            }
            val nb = if (notebookOpt != null) {
                manifest.notebooks.firstOrNull {
                    it.id == notebookOpt || it.name.equals(notebookOpt, ignoreCase = true)
                } ?: throw IllegalArgumentException("Notebook not found: $notebookOpt")
            } else {
                manifest.notebooks.firstOrNull { it.id == manifest.activeNotebookId } ?: manifest.notebooks.first()
            }

            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("notebook", buildJsonObject {
                    put("id", nb.id)
                    put("name", nb.name)
                    put("color", nb.color)
                    put("origin", nb.origin)
                    put("active_source_sha256", nb.activeSourceSha256)
                    put("is_active", nb.id == manifest.activeNotebookId)
                    put("updated_at", nb.updatedAt)
                    put("sections", buildJsonArray {
                        for (sec in nb.sections) {
                            val doc = renderer.readDocument(vaultId, sec.id)
                            add(buildJsonObject {
                                put("id", sec.id)
                                put("name", sec.name)
                                put("page_count", doc.pages.size)
                                if (sec.tag.isNotBlank()) put("tag", sec.tag)
                                put("active_page", if (doc.pages.isEmpty()) 0 else doc.activePage + 1)
                                put("is_active", sec.id == manifest.activeSectionId)
                                put("updated_at", sec.updatedAt)
                                put("pages", buildJsonArray {
                                    doc.pages.forEachIndexed { idx, p ->
                                        add(buildJsonObject {
                                            put("page_id", p.id)
                                            put("page_number", idx + 1)
                                            put("stroke_count", p.strokes.size)
                                            put("image_count", p.images.size)
                                            if (p.problemId.isNotBlank()) {
                                                put("problem_id", p.problemId)
                                                put("scratch", p.scratch)
                                            }
                                        })
                                    }
                                })
                            })
                        }
                    })
                    put("sources", buildJsonArray {
                        for (src in nb.pdfSources) {
                            add(sourceSummaryJson(meta, nb, src, includeDownloadUrl = true))
                        }
                    })
                })
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }

    // 4. wb_create_notebook (Notebook)
    addTool(
        name = "wb_create_notebook",
        description = "Create a hub-managed notebook in Whiteboard2 (synced to all paired devices via source_ops without modifying strokes).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("name") { put("type", "string"); put("description", "Notebook display name") }
                putJsonObject("color") { put("type", "string"); put("description", "Accent hex color like '#E85D75' (optional)") }
            },
            required = listOf("name"),
        ),
        toolAnnotations = writeSource,
    ) { req ->
        toolCall {
            val args = req.arguments
            val name = args.reqString("name").trim()
            require(name.isNotEmpty()) { "Notebook name cannot be blank" }
            val colorHex = normalizeColorHex(args.optString("color") ?: DEFAULT_NOTEBOOK_COLOR)
            val notebookId = "nb-${UUID.randomUUID()}"
            val op = if (onCreateNotebook != null) {
                onCreateNotebook(vaultId, notebookId, name, colorHex)
            } else {
                mirrorAccess.appendCreateNotebookSourceOp(vaultId, notebookId, name, colorHex)
            }
            val meta = mirrorAccess.getMirrorMeta(vaultId)

            val payload = buildJsonObject {
                put("mirror", meta.toJson())
                put("notebook_id", op.notebookId)
                put("name", op.name)
                put("color", op.color)
                put("source_seq", op.sourceSeq)
                put("op_id", op.opId)
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }

    // 5. wb_render_page (Notebook)
    addTool(
        name = "wb_render_page",
        description = "Render one or more handwritten Whiteboard2 pages to PNG/JPEG images (max 4 pages) or a single combined multi-page PDF (max 20 pages, supports 'all'). Defaults to active notebook/section/page.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("notebook") { put("type", "string"); put("description", "Notebook ID or name (default: active)") }
                putJsonObject("section") { put("type", "string"); put("description", "Section ID or name (default: active)") }
                putJsonObject("page") { put("type", "string"); put("description", "1-based page spec: '5', '10-13', '2,5-7', or 'all' (default: active page)") }
                putJsonObject("theme") { put("type", "string"); put("description", "'dark' or 'light' (default: dark)") }
                putJsonObject("scale") { put("type", "number"); put("description", "Render scale 0.5-3.0 (default: 1.5)") }
                putJsonObject("format") { put("type", "string"); put("description", "'png', 'jpeg', or 'pdf' (default: png; 'pdf' merges all selected pages into one PDF)") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val theme = args.optString("theme") ?: "dark"
            val scale = args.optDouble("scale") ?: 1.5
            val format = (args.optString("format") ?: "png").lowercase()

            if (format == "pdf") {
                val bundle = renderer.renderPagesToPdf(
                    vaultId = vaultId,
                    notebookOpt = args.optString("notebook"),
                    sectionOpt = args.optString("section"),
                    pageSpec = args.optString("page"),
                    theme = theme,
                    scale = scale,
                    maxPages = 20,
                )
                val pageNums = bundle.pages.map { it.pageNumber }
                val pageLabel = if (pageNums.size == 1) {
                    "p${pageNums.first()}"
                } else {
                    "p${pageNums.first()}-${pageNums.last()}"
                }
                val filename = "${bundle.sectionId}-$pageLabel.pdf"
                val signedUrl = mediaUrlSigner?.invoke(bundle.file, "application/pdf", filename)
                val outputFile = outputFileBuilder?.invoke(bundle.file, filename)
                val metaJson = buildJsonObject {
                    if (syncWarning != null) put("sync_warning", syncWarning)
                    put("mirror", meta.toJson())
                    put("pdf", buildJsonObject {
                        put("notebook_id", bundle.notebookId)
                        put("notebook_name", bundle.notebookName)
                        put("section_id", bundle.sectionId)
                        put("section_name", bundle.sectionName)
                        put("filename", filename)
                        put("page_numbers", buildJsonArray { pageNums.forEach { add(JsonPrimitive(it)) } })
                        put("page_count", pageNums.size)
                        put("total_pages", bundle.totalPages)
                        put("width", bundle.width)
                        put("height", bundle.height)
                        put("mime_type", "application/pdf")
                        put("file_size_bytes", bundle.file.length())
                        put("cache_hit", bundle.cacheHit)
                        put("updated_at", bundle.updatedAt)
                        if (signedUrl != null) put("media_url", signedUrl)
                        if (outputFile != null) put("file_path", outputFile.absolutePath)
                    })
                    put("pages", buildJsonArray {
                        for (p in bundle.pages) {
                            add(buildJsonObject {
                                put("page_id", p.pageId)
                                put("page_number", p.pageNumber)
                                put("stroke_count", p.strokeCount)
                                put("image_count", p.imageCount)
                            })
                        }
                    })
                }
                val b64 = Base64.encode(bundle.file.readBytes())
                return@toolCall CallToolResult(
                    content = listOf(
                        TextContent(mcpJson.encodeToString(metaJson)),
                        EmbeddedResource(
                            resource = BlobResourceContents(
                                blob = b64,
                                uri = "wb://notebook/${bundle.notebookId}/section/${bundle.sectionId}/pages/$pageLabel.pdf",
                                mimeType = "application/pdf",
                            ),
                        ),
                    ),
                )
            }

            val rendered = renderer.renderPages(
                vaultId = vaultId,
                notebookOpt = args.optString("notebook"),
                sectionOpt = args.optString("section"),
                pageSpec = args.optString("page"),
                theme = theme,
                scale = scale,
                format = format,
                maxPages = 4,
            )

            val blocks = ArrayList<ContentBlock>()
            val metaJson = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("pages", buildJsonArray {
                    for (r in rendered) {
                        val ext = if (r.format == "jpeg") "jpg" else "png"
                        val filename = "${r.sectionId}-p${r.pageNumber}.$ext"
                        val signedUrl = mediaUrlSigner?.invoke(r.file, r.mimeType, filename)
                        val outputFile = outputFileBuilder?.invoke(r.file, filename)
                        add(buildJsonObject {
                            put("notebook_id", r.notebookId)
                            put("notebook_name", r.notebookName)
                            put("section_id", r.sectionId)
                            put("section_name", r.sectionName)
                            put("page_id", r.pageId)
                            put("page_number", r.pageNumber)
                            put("total_pages", r.totalPages)
                            put("stroke_count", r.strokeCount)
                            put("image_count", r.imageCount)
                            put("width", r.width)
                            put("height", r.height)
                            put("mime_type", r.mimeType)
                            put("cache_hit", r.cacheHit)
                            put("updated_at", r.updatedAt)
                            if (signedUrl != null) put("media_url", signedUrl)
                            if (outputFile != null) put("file_path", outputFile.absolutePath)
                        })
                    }
                })
            }
            blocks.add(TextContent(mcpJson.encodeToString(metaJson)))
            for (r in rendered) {
                blocks.add(ImageContent(data = Base64.encode(r.file.readBytes()), mimeType = r.mimeType))
            }
            CallToolResult(content = blocks)
        }
    }

    // 6. wb_list_sources (Source)
    addTool(
        name = "wb_list_sources",
        description = "List all sources attached to one notebook or across all notebooks, with sync status and download URLs.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("notebook") { put("type", "string"); put("description", "Optional notebook ID or name filter") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val notebookOpt = args.optString("notebook")
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val manifest = renderer.readManifest(vaultId)

            val notebooks = if (notebookOpt != null) {
                val found = manifest.notebooks.firstOrNull {
                    it.id == notebookOpt || it.name.equals(notebookOpt, ignoreCase = true)
                } ?: throw IllegalArgumentException("Notebook not found: $notebookOpt")
                listOf(found)
            } else {
                manifest.notebooks
            }

            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("sources", buildJsonArray {
                    for (nb in notebooks) {
                        for (src in nb.pdfSources) {
                            add(sourceSummaryJson(meta, nb, src, includeDownloadUrl = true))
                        }
                    }
                })
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }

    // 7. wb_get_source (Source)
    addTool(
        name = "wb_get_source",
        description = "Inspect an attached source: returns metadata, TOC/outline, recent opened pages, sync status, download URL, and optionally extracts text/images if 'pages' is provided.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("notebook") { put("type", "string"); put("description", "Notebook ID or name (default: active)") }
                putJsonObject("source") { put("type", "string"); put("description", "Source SHA-256 or filename (default: active source)") }
                putJsonObject("pages") { put("type", "string"); put("description", "Optional 1-based page spec to inspect immediately (e.g. '1-3' or '5')") }
                putJsonObject("mode") { put("type", "string"); put("description", "'text', 'image', or 'both' when pages is set (default: text)") }
                putJsonObject("dpi") { put("type", "integer"); put("description", "Render DPI 72-300 for image mode (default: 150)") }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val (nb, src, blobFile) = resolveSource(meta, args.optString("notebook"), args.optString("source"))
            val synced = blobFile != null && blobFile.exists()
            val info = if (synced) sourceInspector.getSourceInfo(blobFile) else null
            val downloadUrl = if (synced && mediaUrlSigner != null) {
                mediaUrlSigner(blobFile, "application/pdf", src.name)
            } else {
                null
            }

            val pagesSpec = args.optString("pages")
            val mode = args.optString("mode") ?: "text"
            val dpi = args.optInt("dpi") ?: 150
            val pageResults = if (pagesSpec != null) {
                require(synced) { "Source blob ${src.sha256} is not synced yet" }
                sourceInspector.readSourcePages(blobFile, src.sha256, pagesSpec, mode, dpi)
            } else {
                emptyList()
            }

            val blocks = ArrayList<ContentBlock>()
            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("notebook_id", nb.id)
                put("notebook_name", nb.name)
                put("sha256", src.sha256)
                put("name", src.name)
                put("kind", src.kind)
                put("origin", src.origin)
                put("page_count", info?.pageCount ?: src.pageCount)
                put("last_page", src.lastPage + 1)
                put("recent_pages", buildJsonArray { src.recentPages.forEach { add(JsonPrimitive(it + 1)) } })
                put("synced", synced)
                if (downloadUrl != null) put("download_url", downloadUrl)
                if (allowLocalPaths && synced) put("file_path", blobFile.absolutePath)
                if (info != null) {
                    put("title", info.title)
                    put("author", info.author)
                    put("subject", info.subject)
                    put("file_size_bytes", info.fileSizeBytes)
                    put("outline", buildJsonArray {
                        for (o in info.outline) {
                            add(buildJsonObject {
                                put("title", o.title)
                                if (o.page != null) put("page", o.page)
                                put("level", o.level)
                            })
                        }
                    })
                }
                if (pageResults.isNotEmpty()) {
                    put("pages", buildJsonArray {
                        for (pr in pageResults) {
                            add(buildJsonObject {
                                put("page_number", pr.pageNumber)
                                if (pr.text != null) put("text", pr.text)
                                if (pr.imageFile != null && pr.mimeType != null) {
                                    val pageFilename = "${src.sha256}-p${pr.pageNumber}.png"
                                    if (mediaUrlSigner != null) {
                                        put("media_url", mediaUrlSigner(pr.imageFile, pr.mimeType, pageFilename))
                                    }
                                    if (outputFileBuilder != null) {
                                        put("file_path", outputFileBuilder(pr.imageFile, pageFilename).absolutePath)
                                    }
                                }
                            })
                        }
                    })
                }
            }
            blocks.add(TextContent(mcpJson.encodeToString(payload)))
            for (pr in pageResults) {
                val img = pr.imageFile ?: continue
                blocks.add(ImageContent(data = Base64.encode(img.readBytes()), mimeType = pr.mimeType!!))
            }
            CallToolResult(content = blocks)
        }
    }

    // 8. wb_read_source_pages (Source)
    addTool(
        name = "wb_read_source_pages",
        description = "Read text and/or rendered PNG images of specific pages from an attached source (max 10 text pages or 3 image pages per call).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("source") { put("type", "string"); put("description", "Source SHA-256 or filename") }
                putJsonObject("notebook") { put("type", "string"); put("description", "Optional notebook ID or name filter") }
                putJsonObject("pages") { put("type", "string"); put("description", "1-based page spec (default: last opened page)") }
                putJsonObject("mode") { put("type", "string"); put("description", "'text', 'image', or 'both' (default: text)") }
                putJsonObject("dpi") { put("type", "integer"); put("description", "Render DPI 72-300 (default: 150)") }
            },
            required = listOf("source"),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        toolCall {
            val syncWarning = runBeforeReadSync()
            val args = req.arguments
            val sourceQuery = args.reqString("source")
            val meta = mirrorAccess.getMirrorMeta(vaultId)
            val (nb, src, blobFile) = resolveSource(meta, args.optString("notebook"), sourceQuery)
            require(blobFile != null && blobFile.exists()) { "Source blob ${src.sha256} is not synced yet" }

            val pagesSpec = args.optString("pages") ?: "${src.lastPage + 1}"
            val mode = args.optString("mode") ?: "text"
            val dpi = args.optInt("dpi") ?: 150
            val results = sourceInspector.readSourcePages(blobFile, src.sha256, pagesSpec, mode, dpi)

            val blocks = ArrayList<ContentBlock>()
            val payload = buildJsonObject {
                if (syncWarning != null) put("sync_warning", syncWarning)
                put("mirror", meta.toJson())
                put("notebook_id", nb.id)
                put("notebook_name", nb.name)
                put("sha256", src.sha256)
                put("name", src.name)
                put("kind", src.kind)
                put("pages", buildJsonArray {
                    for (pr in results) {
                        add(buildJsonObject {
                            put("page_number", pr.pageNumber)
                            if (pr.text != null) put("text", pr.text)
                            if (pr.imageFile != null && pr.mimeType != null) {
                                val pageFilename = "${src.sha256}-p${pr.pageNumber}.png"
                                if (mediaUrlSigner != null) {
                                    put("media_url", mediaUrlSigner(pr.imageFile, pr.mimeType, pageFilename))
                                }
                                if (outputFileBuilder != null) {
                                    put("file_path", outputFileBuilder(pr.imageFile, pageFilename).absolutePath)
                                }
                            }
                        })
                    }
                })
            }
            blocks.add(TextContent(mcpJson.encodeToString(payload)))
            for (pr in results) {
                val img = pr.imageFile ?: continue
                blocks.add(ImageContent(data = Base64.encode(img.readBytes()), mimeType = pr.mimeType!!))
            }
            CallToolResult(content = blocks)
        }
    }

    // 9. wb_add_source (Source)
    addTool(
        name = "wb_add_source",
        description = if (allowLocalPaths) {
            "Attach a PDF source to a Whiteboard2 notebook from a local file path, URL, or base64 payload. Verifies %PDF- header, hashes, counts pages, stores blob, and syncs to devices."
        } else {
            "Attach a PDF source to a Whiteboard2 notebook from a URL or base64 payload. Verifies %PDF- header, hashes, counts pages, stores blob, and syncs to devices."
        },
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("notebook") { put("type", "string"); put("description", "Target notebook ID or name") }
                putJsonObject("filename") {
                    put("type", "string")
                    put(
                        "description",
                        if (allowLocalPaths) {
                            "Source display filename (optional when local_path is set; defaults to file basename)"
                        } else {
                            "Source display filename (e.g. 'lecture-04.pdf')"
                        },
                    )
                }
                putJsonObject("url") { put("type", "string"); put("description", "HTTP/HTTPS URL to fetch the PDF from") }
                putJsonObject("base64_pdf") { put("type", "string"); put("description", "Raw base64-encoded PDF bytes") }
                if (allowLocalPaths) {
                    putJsonObject("local_path") { put("type", "string"); put("description", "Local filesystem path to PDF file") }
                }
            },
            required = if (allowLocalPaths) listOf("notebook") else listOf("notebook", "filename"),
        ),
        toolAnnotations = writeSource,
    ) { req ->
        toolCall {
            val args = req.arguments
            val notebookOpt = args.reqString("notebook")
            val url = args.optString("url")
            val base64Pdf = args.optString("base64_pdf")
            val localPath = args.optString("local_path")

            if (localPath != null && !allowLocalPaths) {
                throw IllegalArgumentException("local_path is not permitted on this MCP endpoint")
            }
            val providedCount = listOfNotNull(url, base64Pdf, localPath).size
            require(providedCount == 1) {
                if (allowLocalPaths) {
                    "Provide exactly one of 'local_path', 'url', or 'base64_pdf'"
                } else {
                    "Provide exactly one of 'url' or 'base64_pdf'"
                }
            }

            val filename = (args.optString("filename") ?: localPath?.let { File(it).name })?.trim()
                ?: throw IllegalArgumentException("Missing required parameter 'filename'")
            require(filename.isNotEmpty()) { "filename cannot be blank" }

            val manifest = renderer.readManifest(vaultId)
            val notebook = manifest.notebooks.firstOrNull {
                it.id == notebookOpt || it.name.equals(notebookOpt, ignoreCase = true)
            } ?: throw IllegalArgumentException("Notebook not found: $notebookOpt")

            val pdfBytes = when {
                localPath != null -> {
                    val file = File(localPath)
                    require(file.isFile) { "Local file not found: $localPath" }
                    require(file.length() <= MAX_BLOB_BYTES) { "Source exceeds maximum size of $MAX_BLOB_BYTES bytes" }
                    file.readBytes()
                }
                url != null -> fetchPdfSafely(fetchClient, url)
                else -> Base64.decode(base64Pdf!!)
            }
            require(pdfBytes.size <= MAX_BLOB_BYTES) { "Source exceeds maximum size of $MAX_BLOB_BYTES bytes" }
            require(pdfBytes.size >= 5 && pdfBytes.copyOfRange(0, 5).decodeToString() == "%PDF-") {
                "Payload is not a valid PDF (missing %PDF- header)"
            }

            val sha256 = sha256Hex(pdfBytes)
            val pageCount = sourceInspector.countPages(pdfBytes)
            val externalUrl = url.orEmpty()
            val (op, storedFile) = if (onAttachSource != null) {
                onAttachSource(vaultId, notebook.id, sha256, filename, pageCount, "pdf", pdfBytes, externalUrl)
            } else {
                val metaBefore = mirrorAccess.getMirrorMeta(vaultId)
                val stored = mirrorAccess.putBlobBytes(metaBefore.tenantId, sha256, "application/pdf", pdfBytes)
                val env = mirrorAccess.appendAttachSourceOp(
                    vaultId = vaultId,
                    notebookId = notebook.id,
                    sha256 = sha256,
                    filename = filename,
                    pageCount = pageCount,
                    kind = "pdf",
                    externalUrl = externalUrl,
                )
                env to stored
            }
            val metaAfter = mirrorAccess.getMirrorMeta(vaultId)

            val payload = buildJsonObject {
                put("mirror", metaAfter.toJson())
                put("notebook_id", notebook.id)
                put("notebook_name", notebook.name)
                put("sha256", sha256)
                put("filename", filename)
                put("kind", "pdf")
                put("page_count", pageCount)
                put("file_size_bytes", pdfBytes.size)
                put("source_seq", op.sourceSeq)
                put("op_id", op.opId)
                if (mediaUrlSigner != null && storedFile != null) {
                    put("download_url", mediaUrlSigner(storedFile, "application/pdf", filename))
                }
                if (allowLocalPaths && storedFile != null) {
                    put("file_path", storedFile.absolutePath)
                }
            }
            CallToolResult(content = listOf(TextContent(mcpJson.encodeToString(payload))))
        }
    }
}

class Wb2McpServer(
    private val mirrorAccess: MirrorAccess,
    private val renderer: Wb2Renderer,
    private val sourceInspector: SourceInspector,
    private val authenticator: McpAuthenticator,
    httpClient: HttpClient = createMcpFetchClient(),
    private val courseStore: CourseStore? = null,
) : AutoCloseable {
    private val fetchClient: HttpClient = httpClient.config { followRedirects = false }

    fun installRoutes(route: Route) {
        val transportConfig = StreamableHttpServerTransport.Configuration(
            enableJsonResponse = true,
            enableDnsRebindingProtection = false,
        )

        route.post("/mcp") {
            val principal = authenticator.authenticateMcp(call) ?: return@post
            val transport = StreamableHttpServerTransport(transportConfig).apply {
                setSessionIdGenerator(null)
            }
            val server = buildMcpServer(principal)
            val session = server.createSession(transport)
            try {
                transport.handlePostRequest(null, call)
            } finally {
                runCatching { session.close() }
                runCatching { transport.close() }
            }
        }

        route.get("/mcp") {
            authenticator.authenticateMcp(call) ?: return@get
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respond(HttpStatusCode.MethodNotAllowed, "Stateless Streamable HTTP MCP server: use POST /mcp")
        }

        route.delete("/mcp") {
            authenticator.authenticateMcp(call) ?: return@delete
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respond(HttpStatusCode.MethodNotAllowed, "Stateless Streamable HTTP MCP server: sessions are not used")
        }
    }

    private fun buildMcpServer(principal: McpPrincipal): Server = Server(
        serverInfo = Implementation(name = "whiteboard2-mcp", version = "1.0.0"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
    ).apply {
        registerWb2McpTools(
            vaultId = principal.vaultId,
            mirrorAccess = mirrorAccess,
            renderer = renderer,
            sourceInspector = sourceInspector,
            fetchClient = fetchClient,
            mediaUrlSigner = { file, contentType, filename ->
                authenticator.signMediaUrl(file, contentType, filename)
            },
        )
        if (courseStore != null) {
            registerCourseTools(principal.vaultId, mirrorAccess, renderer, courseStore)
        }
    }

    override fun close() {
        fetchClient.close()
    }
}

private fun MirrorMeta.toJson(): JsonObject = buildJsonObject {
    put("writerDeviceName", writerDeviceName ?: "")
    put("writerEpoch", writerEpoch)
    put("syncSeq", syncSeq)
    put("lastSyncedAt", lastSyncedAt)
    put("writerOnline", writerOnline)
}

internal suspend inline fun toolCall(block: () -> CallToolResult): CallToolResult =
    try {
        block()
    } catch (e: IllegalArgumentException) {
        CallToolResult(content = listOf(TextContent("Error: ${e.message}")), isError = true)
    } catch (e: IllegalStateException) {
        CallToolResult(content = listOf(TextContent("Error: ${e.message}")), isError = true)
    }

internal fun JsonObject?.optString(key: String): String? =
    this?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun JsonObject?.reqString(key: String): String =
    optString(key) ?: throw IllegalArgumentException("Missing required parameter '$key'")

internal fun JsonObject?.optInt(key: String): Int? =
    this?.get(key)?.jsonPrimitive?.intOrNull

private fun JsonObject?.optDouble(key: String): Double? =
    this?.get(key)?.jsonPrimitive?.doubleOrNull

internal fun JsonObject?.optBool(key: String): Boolean? =
    this?.get(key)?.jsonPrimitive?.booleanOrNull

private fun normalizeColorHex(hex: String): String {
    val digits = hex.trim().removePrefix("#")
    require(digits.length == 6 || digits.length == 8) {
        "Invalid hex color '$hex' (expected #RRGGBB or #AARRGGBB)"
    }
    digits.toLong(16)
    return "#${digits.takeLast(6).uppercase()}"
}

private suspend fun fetchPdfSafely(fetchClient: HttpClient, initialUrl: String): ByteArray {
    var currentUri = validateExternalUrl(initialUrl)
    var hops = 0
    while (true) {
        val response = fetchClient.get(currentUri.toString())
        if (response.status.value in setOf(301, 302, 303, 307, 308)) {
            require(hops < 3) { "Too many redirects while fetching source URL" }
            val location = response.headers[HttpHeaders.Location]
                ?: throw IllegalArgumentException("Redirect response missing Location header")
            currentUri = validateExternalUrl(currentUri.resolve(location).toString())
            hops++
            continue
        }
        require(response.status.value in 200..299) {
            "Failed to fetch source URL: HTTP ${response.status.value}"
        }
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        require(contentLength == null || contentLength <= MAX_BLOB_BYTES) {
            "Source exceeds maximum size of $MAX_BLOB_BYTES bytes"
        }
        return response.readRawBytes()
    }
}

internal fun validateExternalUrl(rawUrl: String): URI {
    val uri = runCatching { URI(rawUrl) }.getOrNull()
        ?: throw IllegalArgumentException("Invalid URL: $rawUrl")
    val scheme = uri.scheme?.lowercase()
    require(scheme == "http" || scheme == "https") { "url must be http:// or https://" }
    val host = uri.host?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("URL missing host: $rawUrl")
    val addresses = InetAddress.getAllByName(host)
    require(addresses.isNotEmpty()) { "Could not resolve host: $host" }
    for (addr in addresses) {
        require(!isBlockedSsrfAddress(addr)) {
            "Blocked private or non-public address for host '$host'"
        }
    }
    return uri
}

internal fun isBlockedSsrfAddress(addr: InetAddress): Boolean {
    if (addr.isLoopbackAddress ||
        addr.isAnyLocalAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress
    ) {
        return true
    }
    val bytes = addr.address
    if (bytes.size == 4) {
        return isBlockedIpv4Bytes(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF)
    }
    if (bytes.size == 16) {
        val b0 = bytes[0].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return true
        val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() &&
            bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            return isBlockedIpv4Bytes(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
        }
    }
    return false
}

private fun isBlockedIpv4Bytes(b0: Int, b1: Int): Boolean =
    b0 == 0 ||
        b0 == 10 ||
        b0 == 127 ||
        (b0 == 100 && (b1 and 0xC0) == 64) ||
        (b0 == 169 && b1 == 254) ||
        (b0 == 172 && b1 in 16..31) ||
        (b0 == 192 && b1 == 168)
