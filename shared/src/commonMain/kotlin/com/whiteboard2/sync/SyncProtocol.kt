package com.whiteboard2.sync

import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.NotebookMeta
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Whiteboard Sync Protocol v4.
 *
 * Text WebSocket frames carry JSON-encoded [SyncMessage] envelopes discriminated by `"type"`.
 * Binary WebSocket frames carry raw `whiteboard.db` SQLite bytes for Android -> Desktop full
 * presync on connect.
 */
const val WHITEBOARD_PROTOCOL_VERSION = 4
const val DEFAULT_SYNC_PORT = 9876
const val DEFAULT_USB_SYNC_URL = "ws://127.0.0.1:$DEFAULT_SYNC_PORT"

val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class SyncPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 0.5f,
) {
    fun toWbPoint(): WbPoint = WbPoint(x = x, y = y, pressure = pressure)

    companion object {
        fun fromWbPoint(point: WbPoint): SyncPoint =
            SyncPoint(x = point.x, y = point.y, pressure = point.pressure)
    }
}

@Serializable
data class SyncStroke(
    val id: String,
    val tool: WbTool = WbTool.PEN,
    val color: String,
    val size: Float,
    val points: List<SyncPoint> = emptyList(),
    @SerialName("encoded_inputs")
    val encodedInputs: String? = null,
) {
    fun toWbStroke(): WbStroke = WbStroke(
        id = id,
        color = color,
        size = size,
        tool = tool,
        points = points.map { it.toWbPoint() },
        encodedInputs = encodedInputs,
    )

    companion object {
        fun fromWbStroke(stroke: WbStroke): SyncStroke =
            if (stroke.encodedInputs != null) {
                SyncStroke(
                    id = stroke.id,
                    tool = stroke.tool,
                    color = stroke.color,
                    size = stroke.size,
                    points = emptyList(),
                    encodedInputs = stroke.encodedInputs,
                )
            } else {
                SyncStroke(
                    id = stroke.id,
                    tool = stroke.tool,
                    color = stroke.color,
                    size = stroke.size,
                    points = stroke.points.map(SyncPoint::fromWbPoint),
                    encodedInputs = null,
                )
            }
    }
}

@Serializable
data class SyncPage(
    val id: String = "page-1",
    val background: WbPaperTemplate = WbPaperTemplate.DOTS,
    val strokes: List<SyncStroke> = emptyList(),
    val images: List<WbImage> = emptyList(),
) {
    fun toWbPage(): WbPage = WbPage(
        id = id,
        background = background,
        strokes = strokes.map { it.toWbStroke() },
        images = images,
    )

    companion object {
        fun fromWbPage(page: WbPage): SyncPage = SyncPage(
            id = page.id,
            background = page.background,
            strokes = page.strokes.map(SyncStroke::fromWbStroke),
            images = page.images,
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface SyncMessage {

    @Serializable
    @SerialName("hello")
    data class Hello(
        @SerialName("device_id")
        val deviceId: String = "",
        @SerialName("device_name")
        val deviceName: String,
        @SerialName("protocol_version")
        val protocolVersion: Int = WHITEBOARD_PROTOCOL_VERSION,
    ) : SyncMessage

    @Serializable
    @SerialName("workspace_sync")
    data class WorkspaceSync(
        val notebooks: List<NotebookMeta>,
        @SerialName("active_notebook_id")
        val activeNotebookId: String,
        @SerialName("active_section_id")
        val activeSectionId: String,
        val theme: String = "dark",
    ) : SyncMessage

    @Serializable
    @SerialName("section_snapshot")
    data class SectionSnapshot(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("section_id")
        val sectionId: String,
        val title: String = "",
        @SerialName("active_page")
        val activePage: Int = 0,
        val pages: List<SyncPage> = listOf(SyncPage()),
        val rev: Long = 0L,
        @SerialName("portrait_sheet_height")
        val portraitSheetHeight: Float? = null,
    ) : SyncMessage {
        fun toWbDocument(): WbDocument = WbDocument(
            version = 2,
            activePage = activePage.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
            pages = if (pages.isEmpty()) listOf(WbPage()) else pages.map { it.toWbPage() },
            canvasHeight = portraitSheetHeight ?: DEFAULT_PORTRAIT_SHEET_HEIGHT,
        )
    }

    @Serializable
    @SerialName("ping")
    data class Ping(val ts: Long) : SyncMessage

    @Serializable
    @SerialName("pong")
    data class Pong(val ts: Long) : SyncMessage

    @Serializable
    @SerialName("create_notebook")
    data class CreateNotebook(
        val id: String,
        val name: String,
        val color: String,
        @SerialName("work_dir")
        val workDir: String = "",
    ) : SyncMessage

    @Serializable
    @SerialName("set_notebook_path")
    data class SetNotebookPath(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("work_dir")
        val workDir: String,
    ) : SyncMessage

    @Serializable
    @SerialName("rename_notebook")
    data class RenameNotebook(
        @SerialName("notebook_id")
        val notebookId: String,
        val name: String,
    ) : SyncMessage

    @Serializable
    @SerialName("delete_notebook")
    data class DeleteNotebook(
        @SerialName("notebook_id")
        val notebookId: String,
    ) : SyncMessage

    @Serializable
    @SerialName("create_section")
    data class CreateSection(
        val id: String,
        @SerialName("notebook_id")
        val notebookId: String,
        val name: String,
    ) : SyncMessage

    @Serializable
    @SerialName("rename_section")
    data class RenameSection(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("section_id")
        val sectionId: String,
        val name: String,
    ) : SyncMessage

    @Serializable
    @SerialName("delete_section")
    data class DeleteSection(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("section_id")
        val sectionId: String,
    ) : SyncMessage

    @Serializable
    @SerialName("select_section")
    data class SelectSection(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("section_id")
        val sectionId: String,
    ) : SyncMessage

    @Serializable
    @SerialName("stroke_begin")
    data class StrokeBegin(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("stroke_id")
        val strokeId: String,
        val tool: WbTool,
        val color: String,
        val size: Float,
        val point: SyncPoint,
    ) : SyncMessage

    @Serializable
    @SerialName("stroke_points")
    data class StrokePoints(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("stroke_id")
        val strokeId: String,
        val points: List<SyncPoint>,
    ) : SyncMessage

    @Serializable
    @SerialName("stroke_end")
    data class StrokeEnd(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("stroke_id")
        val strokeId: String,
    ) : SyncMessage

    @Serializable
    @SerialName("add_strokes")
    data class AddStrokes(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        val strokes: List<SyncStroke>,
    ) : SyncMessage

    @Serializable
    @SerialName("erase_strokes")
    data class EraseStrokes(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("stroke_ids")
        val strokeIds: List<String>,
    ) : SyncMessage

    @Serializable
    @SerialName("replace_strokes")
    data class ReplaceStrokes(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        val strokes: List<SyncStroke>,
    ) : SyncMessage

    @Serializable
    @SerialName("add_page")
    data class AddPage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_id")
        val pageId: String,
        val background: WbPaperTemplate,
    ) : SyncMessage

    @Serializable
    @SerialName("delete_page")
    data class DeletePage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
    ) : SyncMessage

    @Serializable
    @SerialName("select_page")
    data class SelectPage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
    ) : SyncMessage

    @Serializable
    @SerialName("clear_page")
    data class ClearPage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
    ) : SyncMessage

    @Serializable
    @SerialName("set_background")
    data class SetBackground(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        val background: WbPaperTemplate,
    ) : SyncMessage

    @Serializable
    @SerialName("set_theme")
    data class SetTheme(
        val theme: String,
    ) : SyncMessage

    @Serializable
    @SerialName("open_qalc")
    data class OpenQalc(
        @SerialName("notebook_name")
        val notebookName: String,
        @SerialName("section_name")
        val sectionName: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("notebook_path")
        val notebookPath: String = "",
    ) : SyncMessage

    @Serializable
    @SerialName("qalc_error")
    data class QalcError(
        val message: String,
    ) : SyncMessage

    @Serializable
    @SerialName("add_image")
    data class AddImage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        val image: WbImage,
    ) : SyncMessage

    @Serializable
    @SerialName("update_image")
    data class UpdateImage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("image_id")
        val imageId: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    ) : SyncMessage

    @Serializable
    @SerialName("delete_image")
    data class DeleteImage(
        @SerialName("section_id")
        val sectionId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("image_id")
        val imageId: String,
    ) : SyncMessage

    @Serializable
    @SerialName("update_pdf_state")
    data class UpdatePdfState(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("pdf_name")
        val pdfName: String,
        @SerialName("pdf_sha256")
        val pdfSha256: String,
        @SerialName("pdf_page_count")
        val pdfPageCount: Int,
        @SerialName("pdf_last_page")
        val pdfLastPage: Int,
        @SerialName("pdf_recent_pages")
        val pdfRecentPages: List<Int>,
    ) : SyncMessage

    @Serializable
    @SerialName("request_pdf")
    data class RequestPdf(
        @SerialName("notebook_id")
        val notebookId: String,
        @SerialName("pdf_sha256")
        val pdfSha256: String,
    ) : SyncMessage

    @Serializable
    @SerialName("pdf_chunk")
    data class PdfChunk(
        @SerialName("pdf_sha256")
        val pdfSha256: String,
        @SerialName("chunk_index")
        val chunkIndex: Int,
        @SerialName("total_chunks")
        val totalChunks: Int,
        @SerialName("data_base64")
        val dataBase64: String,
    ) : SyncMessage
}

sealed interface SyncConnectionState {
    data class Disconnected(val error: String? = null) : SyncConnectionState
    data class Connecting(val url: String) : SyncConnectionState
    data class Connected(
        val url: String,
        val peerName: String = "",
        val latencyMs: Long? = null,
    ) : SyncConnectionState
}
