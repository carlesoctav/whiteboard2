package com.whiteboard2.server.mcp

import com.whiteboard2.db.WbReader
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.server.render.RenderedPage
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.MirrorMeta
import com.whiteboard2.server.typst.TypstChecker
import com.whiteboard2.sync.wire.WbOpPayload
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** Sends changes of notes and items to the tablet, see [com.whiteboard2.server.sync.VaultMirrorProjector.change]. */
typealias SendChange = suspend (notebookId: String, make: (WbReader) -> List<WbOpPayload>) -> Unit

/** What every tool needs. */
internal class ToolContext(
    val vaultId: String,
    val mirrorAccess: MirrorAccess,
    val renderer: Wb2Renderer,
    val sources: SourceInspector,
    val typst: TypstChecker,
    val allowLocalPaths: Boolean,
    val beforeReadSync: (suspend () -> String?)?,
    val mediaUrlSigner: ((file: File, contentType: String, filename: String) -> String)?,
    val outputFileBuilder: ((file: File, filename: String) -> File)?,
) {
    /** The state of the mirror at the start of one call. */
    inner class View(val meta: MirrorMeta, private val syncWarning: String?) {
        val lookup = Lookup(renderer.readManifest(vaultId))

        fun JsonObjectBuilder.putMirror() {
            if (syncWarning != null) put("sync_warning", syncWarning)
            putJsonObject("mirror") {
                put("writerDeviceName", meta.writerDeviceName ?: "")
                put("writerEpoch", meta.writerEpoch)
                put("syncSeq", meta.syncSeq)
                put("lastSyncedAt", meta.lastSyncedAt)
                put("writerOnline", meta.writerOnline)
            }
        }

        fun blobOf(source: Source): File? = mirrorAccess.resolveBlobFile(meta.tenantId, source.sha256)?.takeIf { it.exists() }

        fun sourceJson(notebook: Notebook, source: Source, withUrl: Boolean = false): JsonObject = buildJsonObject {
            val blob = blobOf(source)
            put("notebook_id", notebook.id)
            put("notebook_name", notebook.name)
            put("sha256", source.sha256)
            put("name", source.name)
            put("kind", source.kind)
            put("origin", source.origin)
            put("page_count", source.pageCount)
            put("last_page", source.lastPage + 1)
            put("recent_pages", buildJsonArray { source.recentPages.forEach { add(JsonPrimitive(it + 1)) } })
            put("is_active", notebook.activeSource?.sha256 == source.sha256)
            put("synced", blob != null)
            if (withUrl && blob != null && mediaUrlSigner != null) put("download_url", mediaUrlSigner.invoke(blob, "application/pdf", source.name))
            if (allowLocalPaths && blob != null) put("file_path", blob.absolutePath)
        }
    }

    /** For a tool that reads: a desktop gets the newest notes first. */
    suspend fun view(): View {
        val warning = beforeReadSync?.invoke()?.takeIf { it.isNotBlank() }
        return View(mirrorAccess.getMirrorMeta(vaultId), warning)
    }

    fun itemJson(found: FoundItem): JsonObject = buildJsonObject { putItem(found) }

    fun JsonObjectBuilder.putItem(found: FoundItem) {
        val item = found.item
        put("id", item.id)
        put("type", item.type.dbValue)
        put("title", item.title)
        put("notebook_id", found.notebook.id)
        put("notebook_name", found.notebook.name)
        found.note?.let { note ->
            put("note_id", note.id)
            put("note_name", note.name)
            put("position", note.items.indexOfFirst { it.id == item.id } + 1)
        }
        if (found.alsoIn.isNotEmpty()) putJsonArray("also_in") {
            for (note in found.alsoIn) addJsonObject {
                put("note_id", note.id)
                put("note_name", note.name)
            }
        }
        if (item.reference.isNotEmpty()) put("reference", item.reference)
        found.notebook.sources.firstOrNull { it.sha256 == item.sourceSha256 }?.let { put("source", it.name) }
        if (item.sourcePage > 0) put("source_page", item.sourcePage)
        if (item.type == ItemType.PROBLEM) {
            put("status", item.status.name.lowercase())
            put("written_page_count", item.writtenPages)
            put("needs_mark", item.needsMark)
            put("solution_unlocked", item.solutionUnlocked)
        }
    }

    fun renderedJson(page: RenderedPage): JsonObject = buildJsonObject {
        val target = page.target
        val filename = "${target.docId}-p${page.pageNumber}.${if (page.format == "jpeg") "jpg" else "png"}"
        put("notebook_id", target.notebook.id)
        put("notebook_name", target.notebook.name)
        target.note?.let {
            put("note_id", it.id)
            put("note_name", it.name)
        }
        target.problem?.let {
            put("problem_id", it.id)
            put("problem_title", it.title)
        }
        put("page_id", page.pageId)
        put("page_number", page.pageNumber)
        put("total_pages", page.totalPages)
        put("stroke_count", page.strokeCount)
        put("image_count", page.imageCount)
        put("width", page.width)
        put("height", page.height)
        put("mime_type", page.mimeType)
        put("cache_hit", page.cacheHit)
        put("updated_at", target.problem?.workedAt ?: target.note?.updatedAt)
        mediaUrlSigner?.let { put("media_url", it(page.file, page.mimeType, filename)) }
        outputFileBuilder?.let { put("file_path", it(page.file, filename).absolutePath) }
    }
}

/** The student has written since the last mark. */
internal val ItemMeta.needsMark: Boolean get() = writtenPages > 0 && (verdict == null || workedAt > markedAt)
