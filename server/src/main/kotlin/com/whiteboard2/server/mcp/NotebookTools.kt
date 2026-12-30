package com.whiteboard2.server.mcp

import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.db.Rank
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.server.render.RenderTarget
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.CryptoUtil
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.UUID
import kotlin.io.encoding.Base64

private const val MAX_IMAGE_PAGES = 4
private const val MAX_PDF_PAGES = 20

internal fun Server.registerNotebookTools(context: ToolContext) = with(context) {
    fun JsonObjectBuilder.putNote(note: NoteMeta, activeNoteId: String) {
        put("id", note.id)
        put("name", note.name)
        put("type", note.type.dbValue)
        put("page_count", note.pageCount)
        put("is_active", note.id == activeNoteId)
        put("updated_at", note.updatedAt)
    }

    fun JsonObjectBuilder.putNotebook(notebook: Notebook, activeNotebookId: String) {
        put("id", notebook.id)
        put("name", notebook.name)
        put("color", notebook.color)
        put("origin", notebook.origin)
        put("active_source_sha256", notebook.activeSourceSha256)
        put("is_active", notebook.id == activeNotebookId)
        put("updated_at", notebook.updatedAt)
    }

    addTool(
        name = "wb_context",
        description = "What the student is doing now: the open notebook and note, the pages worked on last (of notes and of problems), " +
            "and the PDFs with the pages read last. Start here when the user says \"my notes\" or \"this page\".",
        inputSchema = params {
            int("limit", "Most recent pages to list, 1 to 50 (default 5)")
            bool("include_sources", "List the PDFs too (default true)")
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val manifest = view.lookup.manifest
            val pages = renderer.readRecentPages(vaultId, req.arguments.optInt("limit") ?: 5)
            result {
                with(view) { putMirror() }
                put("active_notebook_id", manifest.activeNotebookId)
                put("active_note_id", manifest.activeNoteId)
                putJsonArray("recent_pages") {
                    for (p in pages) addJsonObject {
                        put("notebook_id", p.notebookId)
                        put("notebook_name", p.notebookName)
                        p.noteId?.let { put("note_id", it) }
                        p.noteName?.let { put("note_name", it) }
                        p.noteType?.let { put("note_type", it.dbValue) }
                        p.problemId?.let { put("problem_id", it) }
                        p.problemTitle?.let { put("problem_title", it) }
                        put("page_id", p.pageId)
                        put("page_number", p.pageNumber)
                        put("stroke_count", p.strokeCount)
                        put("image_count", p.imageCount)
                        put("is_active", p.isActive)
                        put("updated_at", p.updatedAt)
                    }
                }
                if (req.arguments.optBool("include_sources") ?: true) {
                    val active = manifest.notebooks.firstOrNull { it.id == manifest.activeNotebookId }
                    val activeSource = active?.activeSource
                    if (activeSource != null) put("active_source", view.sourceJson(active, activeSource))
                    putJsonArray("other_sources") {
                        manifest.notebooks.sortedByDescending { it.id == active?.id }
                            .flatMap { nb -> nb.sources.map { nb to it } }
                            .filterNot { (nb, source) -> nb.id == active?.id && source.sha256 == activeSource?.sha256 }
                            .forEach { (nb, source) -> add(view.sourceJson(nb, source)) }
                    }
                }
            }
        }
    }

    addTool(
        name = "wb_list_notebooks",
        description = "List all notebooks with their notes, quizzes and reviews, and their PDFs.",
        inputSchema = params {
            bool("include_notes", "List the notes of each notebook (default true)")
            bool("include_sources", "List the PDFs of each notebook (default true)")
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val manifest = view.lookup.manifest
            val includeNotes = req.arguments.optBool("include_notes") ?: true
            val includeSources = req.arguments.optBool("include_sources") ?: true
            result {
                with(view) { putMirror() }
                put("active_notebook_id", manifest.activeNotebookId)
                put("active_note_id", manifest.activeNoteId)
                putJsonArray("notebooks") {
                    for (nb in manifest.notebooks) addJsonObject {
                        putNotebook(nb, manifest.activeNotebookId)
                        put("problem_count", nb.problems.size)
                        if (includeNotes) putJsonArray("notes") {
                            for (note in nb.notes) addJsonObject {
                                putNote(note, manifest.activeNoteId)
                                put("problem_count", note.items.count { it.type == ItemType.PROBLEM })
                                put("explanation_count", note.items.count { it.type == ItemType.EXPLANATION })
                            }
                        }
                        if (includeSources) putJsonArray("sources") { nb.sources.forEach { add(view.sourceJson(nb, it)) } }
                    }
                }
            }
        }
    }

    addTool(
        name = "wb_get_notebook",
        description = "One notebook in full: every note with its pages, problems and explanations, and the PDFs.",
        inputSchema = params { text("notebook", "Id or name (default: the open notebook)") },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val manifest = view.lookup.manifest
            val nb = view.lookup.notebook(req.arguments.optString("notebook"))
            result {
                with(view) { putMirror() }
                putJsonObject("notebook") {
                    putNotebook(nb, manifest.activeNotebookId)
                    putJsonArray("notes") {
                        for (note in nb.notes) addJsonObject {
                            putNote(note, manifest.activeNoteId)
                            val doc = renderer.readDocument(vaultId, note.id)
                            put("active_page", if (doc.pages.isEmpty()) 0 else doc.activePage + 1)
                            putJsonArray("pages") {
                                doc.pages.forEachIndexed { i, page ->
                                    addJsonObject {
                                        put("page_id", page.id)
                                        put("page_number", i + 1)
                                        put("stroke_count", page.strokes.size)
                                        put("image_count", page.images.size)
                                    }
                                }
                            }
                            putJsonArray("items") { view.lookup.items(FoundNote(nb, note)).forEach { add(itemJson(it)) } }
                        }
                    }
                    val withoutNote = view.lookup.items(nb.id).filter { it.note == null }
                    if (withoutNote.isNotEmpty()) putJsonArray("items_in_no_note") { withoutNote.forEach { add(itemJson(it)) } }
                    putJsonArray("sources") { nb.sources.forEach { add(view.sourceJson(nb, it, withUrl = true)) } }
                }
            }
        }
    }

    addTool(
        name = "wb_render_page",
        description = "Look at handwriting: pictures of the pages of a note, or of a problem when 'problem' is set. " +
            "Up to $MAX_IMAGE_PAGES pages as png or jpeg, or up to $MAX_PDF_PAGES in one pdf.",
        inputSchema = params {
            text("notebook", "Id or name (default: the open notebook)")
            text("note", "Id or name of a note, quiz or review (default: the open note)")
            text("problem", "Id or title of a problem, to see the student's work on it")
            text("page", "Pages from 1: '5', '10-13', '2,5-7' or 'all' (default: the open page)")
            text("theme", "'dark' or 'light' (default dark)", values = listOf("dark", "light"))
            number("scale", "0.5 to 3.0 (default 1.5)")
            text("format", "'png', 'jpeg' or 'pdf' (default png)", values = listOf("png", "jpeg", "pdf"))
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val problem = args.optString("problem")
            val target = if (problem != null) {
                view.lookup.item(ItemType.PROBLEM, problem, args.optString("notebook"), args.optString("note"))
                    .let { RenderTarget(it.notebook, it.note, it.item) }
            } else {
                view.lookup.note(args.optString("notebook"), args.optString("note")).let { RenderTarget(it.notebook, it.note) }
            }
            val theme = args.optString("theme") ?: "dark"
            val scale = args.optDouble("scale") ?: 1.5
            val format = (args.optString("format") ?: "png").lowercase()
            if (format != "pdf") {
                val pages = renderer.renderPages(vaultId, target, args.optString("page"), theme, scale, format, MAX_IMAGE_PAGES)
                return@toolCall CallToolResult(
                    content = listOf(
                        jsonText {
                            with(view) { putMirror() }
                            putJsonArray("pages") { pages.forEach { add(renderedJson(it)) } }
                        },
                    ) + pages.map { image(it.file.readBytes(), it.mimeType) },
                )
            }

            val bundle = renderer.renderPagesToPdf(vaultId, target, args.optString("page"), theme, scale, MAX_PDF_PAGES)
            val numbers = bundle.pages.map { it.pageNumber }
            val label = if (numbers.size == 1) "p${numbers.first()}" else "p${numbers.first()}-${numbers.last()}"
            val filename = "${target.docId}-$label.pdf"
            CallToolResult(
                content = listOf(
                    jsonText {
                        with(view) { putMirror() }
                        putJsonObject("pdf") {
                            put("notebook_id", target.notebook.id)
                            put("notebook_name", target.notebook.name)
                            target.note?.let {
                                put("note_id", it.id)
                                put("note_name", it.name)
                            }
                            target.problem?.let { put("problem_id", it.id) }
                            put("filename", filename)
                            put("page_numbers", buildJsonArray { numbers.forEach { add(JsonPrimitive(it)) } })
                            put("page_count", numbers.size)
                            put("total_pages", bundle.totalPages)
                            put("mime_type", "application/pdf")
                            put("file_size_bytes", bundle.file.length())
                            put("cache_hit", bundle.cacheHit)
                            mediaUrlSigner?.let { put("media_url", it(bundle.file, "application/pdf", filename)) }
                            outputFileBuilder?.let { put("file_path", it(bundle.file, filename).absolutePath) }
                        }
                    },
                    EmbeddedResource(
                        resource = BlobResourceContents(
                            blob = Base64.encode(bundle.file.readBytes()),
                            uri = "wb://note/${target.docId}/pages/$label.pdf",
                            mimeType = "application/pdf",
                        ),
                    ),
                ),
            )
        }
    }
}

internal fun Server.registerCreateNotebook(
    context: ToolContext,
    create: suspend (notebookId: String, name: String, colorHex: String) -> SourceOpEnvelope,
) = with(context) {
    addTool(
        name = "wb_create_notebook",
        description = "Make a new notebook, for example for a new book or course. It shows up on the tablet.",
        inputSchema = params {
            text("name", "Name of the notebook", required = true)
            text("color", "Color such as '#E85D75' (optional)")
        },
        toolAnnotations = ADDS,
    ) { req ->
        toolCall {
            val name = req.arguments.reqString("name").trim()
            val op = create("nb-${UUID.randomUUID()}", name, normalizeColorHex(req.arguments.optString("color") ?: DEFAULT_NOTEBOOK_COLOR))
            result {
                put("notebook_id", op.notebookId)
                put("name", op.name)
                put("color", op.color)
                put("source_seq", op.sourceSeq)
            }
        }
    }
}

internal fun Server.registerCreateNote(context: ToolContext, send: SendChange) = with(context) {
    addTool(
        name = "wb_create_note",
        description = "Make a note in a notebook, with the problems and explanations in 'items'. First add those with wb_problem_add and " +
            "wb_explanation_add, or find them with wb_problem_list, then make the note. Use type 'quiz' or 'review' to give the student problems, " +
            "and 'missing-semester' for things from earlier courses that the student forgot.",
        inputSchema = params {
            text("notebook", "Id or name of the notebook", required = true)
            text("name", "Name of the note, such as 'Quiz: compact sets'", required = true)
            text("type", "Kind of note (default note)", values = NoteType.entries.map { it.dbValue })
            text("items", "Ids of problems and explanations of this notebook, in order, separated by commas (default: none)")
        },
        toolAnnotations = ADDS,
    ) { req ->
        toolCall {
            val args = req.arguments
            val lookup = view().lookup
            val nb = lookup.notebook(args.reqString("notebook"))
            val name = args.reqString("name").trim()
            val items = args.optString("items").orEmpty().split(",").map(String::trim).filter(String::isNotEmpty)
                .map { lookup.item(it, nb.id).item.id }.distinct()
            val type = args.optString("type")?.let { raw ->
                requireNotNull(NoteType.entries.firstOrNull { it.dbValue == raw.lowercase() }) {
                    "There is no type '$raw'. Use one of: ${NoteType.entries.joinToString { it.dbValue }}"
                }
            } ?: NoteType.NOTE
            val id = "note-${CryptoUtil.randomHex(8)}"
            send(nb.id) { read ->
                val twin = read.manifest().notebooks.firstOrNull { it.id == nb.id }?.notes.orEmpty()
                    .firstOrNull { it.name.equals(name, ignoreCase = true) }
                require(twin == null) { "The notebook '${nb.name}' already has '$name' (${twin?.id}). Use that one, or choose another name." }
                val now = System.currentTimeMillis()
                val ranks = generateSequence(Rank.between(null, null)) { Rank.between(it, null) }
                listOf(WbOpPayload.UpsertNote(id, nb.id, name, type, sortOrder = read.nextNoteOrder(nb.id), updatedAt = now)) +
                    items.zip(ranks.take(items.size).toList()) { item, rank -> WbOpPayload.PutNoteItem(id, item, rank, now) }
            }
            result {
                put("note_id", id)
                put("name", name)
                put("type", type.dbValue)
                put("notebook_id", nb.id)
                put("notebook_name", nb.name)
                put("item_count", items.size)
            }
        }
    }
}

private fun normalizeColorHex(hex: String): String {
    val digits = hex.trim().removePrefix("#")
    require((digits.length == 6 || digits.length == 8) && digits.toLongOrNull(16) != null) {
        "Invalid color '$hex'. Write it as #RRGGBB."
    }
    return "#${digits.takeLast(6).uppercase()}"
}
