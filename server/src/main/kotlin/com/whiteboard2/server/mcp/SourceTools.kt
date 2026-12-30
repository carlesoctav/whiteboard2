package com.whiteboard2.server.mcp

import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.source.SourcePageResult
import com.whiteboard2.sync.wire.MAX_BLOB_BYTES
import com.whiteboard2.sync.wire.SourceOpEnvelope
import io.ktor.client.HttpClient
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import kotlin.io.encoding.Base64

internal class NewSource(
    val notebook: Notebook,
    val sha256: String,
    val filename: String,
    val pageCount: Int,
    val bytes: ByteArray,
    val url: String,
)

internal fun Server.registerSourceTools(context: ToolContext) = with(context) {
    fun JsonObjectBuilder.putPages(source: Source, pages: List<SourcePageResult>) = putJsonArray("pages") {
        for (page in pages) addJsonObject {
            put("page_number", page.pageNumber)
            page.text?.let { put("text", it) }
            val file = page.imageFile ?: return@addJsonObject
            val filename = "${source.sha256}-p${page.pageNumber}.png"
            mediaUrlSigner?.let { put("media_url", it(file, page.mimeType!!, filename)) }
            outputFileBuilder?.let { put("file_path", it(file, filename).absolutePath) }
        }
    }

    fun images(pages: List<SourcePageResult>) = pages.mapNotNull { page -> page.imageFile?.let { image(it.readBytes(), page.mimeType!!) } }

    suspend fun read(view: ToolContext.View, source: Source, pages: String, mode: String?, dpi: Int?): List<SourcePageResult> {
        val blob = requireNotNull(view.blobOf(source)) { "The server doesn't have the file '${source.name}' yet. The tablet must sync first." }
        return sources.readSourcePages(blob, source.sha256, pages, mode ?: "text", dpi ?: 150)
    }

    fun Params.readingParams() {
        text("mode", "'text', 'image' or 'both' (default text). Use 'image' for formulas and figures", values = listOf("text", "image", "both"))
        int("dpi", "Sharpness of the pictures, 72 to 300 (default 150)")
    }

    addTool(
        name = "wb_list_sources",
        description = "List the PDFs (textbooks) of one notebook or of all, with a download link.",
        inputSchema = params { text("notebook", "Id or name (default: all notebooks)") },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val notebooks = req.arguments.optString("notebook")?.let { listOf(view.lookup.notebook(it)) } ?: view.lookup.manifest.notebooks
            result {
                with(view) { putMirror() }
                putJsonArray("sources") {
                    for (nb in notebooks) nb.sources.forEach { add(view.sourceJson(nb, it, withUrl = true)) }
                }
            }
        }
    }

    addTool(
        name = "wb_get_source",
        description = "One PDF: its table of contents, the pages the student read last, and a download link. " +
            "With 'pages' it also returns those pages.",
        inputSchema = params {
            text("notebook", "Id or name (default: the open notebook)")
            text("source", "SHA-256 or file name, a part is enough (default: the open PDF)")
            text("pages", "Pages from 1 to read now, such as '5' or '1-3'")
            readingParams()
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val (nb, source) = view.lookup.source(args.optString("notebook"), args.optString("source"))
            val info = view.blobOf(source)?.let { sources.getSourceInfo(it) }
            val pages = args.optString("pages")?.let { read(view, source, it, args.optString("mode"), args.optInt("dpi")) }.orEmpty()
            CallToolResult(
                content = listOf(
                    jsonText {
                        with(view) { putMirror() }
                        view.sourceJson(nb, source, withUrl = true).forEach { (key, value) -> put(key, value) }
                        if (info != null) {
                            put("page_count", info.pageCount)
                            put("title", info.title)
                            put("author", info.author)
                            put("subject", info.subject)
                            put("file_size_bytes", info.fileSizeBytes)
                            putJsonArray("outline") {
                                for (entry in info.outline) addJsonObject {
                                    put("title", entry.title)
                                    entry.page?.let { put("page", it) }
                                    put("level", entry.level)
                                }
                            }
                        }
                        if (pages.isNotEmpty()) putPages(source, pages)
                    },
                ) + images(pages),
            )
        }
    }

    addTool(
        name = "wb_read_source_pages",
        description = "Read pages of a PDF as text or pictures, at most 10 pages of text or 3 pictures in one call. " +
            "Read the book here before you write a problem from it.",
        inputSchema = params {
            text("source", "SHA-256 or file name, a part is enough", required = true)
            text("notebook", "Id or name (default: all notebooks)")
            text("pages", "Pages of the PDF from 1, such as '12' or '12-15' (default: the page read last)")
            readingParams()
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val (nb, source) = view.lookup.source(args.optString("notebook"), args.reqString("source"))
            val pages = read(view, source, args.optString("pages") ?: "${source.lastPage + 1}", args.optString("mode"), args.optInt("dpi"))
            CallToolResult(
                content = listOf(
                    jsonText {
                        with(view) { putMirror() }
                        put("notebook_id", nb.id)
                        put("notebook_name", nb.name)
                        put("sha256", source.sha256)
                        put("name", source.name)
                        putPages(source, pages)
                    },
                ) + images(pages),
            )
        }
    }
}

internal fun Server.registerAddSource(
    context: ToolContext,
    fetchClient: HttpClient,
    attach: suspend (NewSource) -> Pair<SourceOpEnvelope, File?>,
) = with(context) {
    val places = if (allowLocalPaths) "'local_path', 'url' or 'base64_pdf'" else "'url' or 'base64_pdf'"
    addTool(
        name = "wb_add_source",
        description = "Add a PDF to a notebook. Give exactly one of $places.",
        inputSchema = params {
            text("notebook", "Id or name of the notebook", required = true)
            text(
                "filename",
                if (allowLocalPaths) "Name to show (default: the name of the local file)" else "Name to show, such as 'lecture-04.pdf'",
                required = !allowLocalPaths,
            )
            text("url", "Public http or https address of the PDF")
            text("base64_pdf", "The PDF in base64")
            if (allowLocalPaths) text("local_path", "Path of a PDF on this computer")
        },
        toolAnnotations = ADDS,
    ) { req ->
        toolCall {
            val args = req.arguments
            val url = args.optString("url")
            val base64 = args.optString("base64_pdf")
            val localPath = args.optString("local_path")
            require(localPath == null || allowLocalPaths) { "local_path is not permitted on this MCP endpoint" }
            require(listOfNotNull(url, base64, localPath).size == 1) { "Provide exactly one of $places" }
            val filename = (args.optString("filename") ?: localPath?.let { File(it).name })?.trim()
                ?: throw IllegalArgumentException("Missing required parameter 'filename'")
            val notebook = view().lookup.notebook(args.reqString("notebook"))

            val bytes = when {
                localPath != null -> {
                    val file = File(localPath)
                    require(file.isFile) { "Local file not found: $localPath" }
                    require(file.length() <= MAX_BLOB_BYTES) { "Source exceeds maximum size of $MAX_BLOB_BYTES bytes" }
                    file.readBytes()
                }
                url != null -> fetchPdfSafely(fetchClient, url)
                else -> Base64.decode(base64!!)
            }
            require(bytes.size <= MAX_BLOB_BYTES) { "Source exceeds maximum size of $MAX_BLOB_BYTES bytes" }
            require(bytes.size >= 5 && bytes.copyOfRange(0, 5).decodeToString() == "%PDF-") {
                "Payload is not a valid PDF (missing %PDF- header)"
            }

            val sha256 = sha256Hex(bytes)
            val pageCount = sources.countPages(bytes)
            val (op, file) = attach(NewSource(notebook, sha256, filename, pageCount, bytes, url.orEmpty()))
            result {
                put("notebook_id", notebook.id)
                put("notebook_name", notebook.name)
                put("sha256", sha256)
                put("filename", filename)
                put("page_count", pageCount)
                put("file_size_bytes", bytes.size)
                put("source_seq", op.sourceSeq)
                if (file != null) {
                    mediaUrlSigner?.let { put("download_url", it(file, "application/pdf", filename)) }
                    if (allowLocalPaths) put("file_path", file.absolutePath)
                }
            }
        }
    }
}
