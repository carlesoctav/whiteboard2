package com.whiteboard2.sync.wire

import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.uniquePageId
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

const val INTERNET_SYNC_PROTOCOL_VERSION = 4
const val DEFAULT_BLOB_CHUNK_BYTES = 4 * 1024 * 1024
const val MAX_BLOB_BYTES = 200L * 1024 * 1024

@OptIn(ExperimentalSerializationApi::class)
val InternetSyncJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

object SyncPaths {
    const val BOOTSTRAP_CLAIM = "/sync/v1/bootstrap/claim"
    const val BOOTSTRAP_DECLARE = "/sync/v1/bootstrap/declare"
    const val BOOTSTRAP_LATEST = "/sync/v1/bootstrap/latest"
    fun bootstrapChunk(sessionId: String, index: Int) = "/sync/v1/bootstrap/$sessionId/chunks/$index"
    fun bootstrapStatus(sessionId: String) = "/sync/v1/bootstrap/$sessionId/status"
    fun bootstrapPublish(sessionId: String) = "/sync/v1/bootstrap/$sessionId/publish"

    const val ENROLLMENT_REGISTER = "/sync/v1/enrollment/register"
    const val ENROLLMENT_POST = "/sync/v1/enrollment/post"
    const val ENROLLMENT_ADMIT = "/sync/v1/enrollment/admit"
    fun enrollmentMailbox(handle: String) = "/sync/v1/enrollment/$handle/mailbox"
    fun enrollmentCancel(handle: String) = "/sync/v1/enrollment/$handle/cancel"

    const val TAIL = "/sync/v1/tail"
    const val TAIL_RESOLVE = "/sync/v1/tail/resolve"

    const val BLOBS_DECLARE = "/sync/v1/blobs/declare"
    fun blobChunk(sha256: String, index: Int) = "/sync/v1/blobs/$sha256/chunks/$index"
    fun blobStatus(sha256: String) = "/sync/v1/blobs/$sha256/status"
    fun blobComplete(sha256: String) = "/sync/v1/blobs/$sha256/complete"
    fun blobDownload(sha256: String) = "/sync/v1/blobs/$sha256"

    const val SOURCES_PULL = "/sync/v1/sources/pull"
    fun sourcesPullAfter(seq: Long) = "$SOURCES_PULL?after=$seq&protocol=$INTERNET_SYNC_PROTOCOL_VERSION"
    const val SOURCES_NOTEBOOK = "/sync/v1/sources/notebook"
    const val SOURCES_ATTACH = "/sync/v1/sources/attach"

    const val DEVICES = "/sync/v1/devices"
    const val DEVICES_REVOKE = "/sync/v1/devices/revoke"
    const val HANDOFF = "/sync/v1/handoff"
    const val PROMOTE = "/sync/v1/promote"
    const val EVENTS = "/sync/v1/events"
    const val FEATURES = "/sync/v1/features"
}

@Serializable
data class SyncFeaturesResponse(
    @SerialName("protocol_version")
    val protocolVersion: Int = INTERNET_SYNC_PROTOCOL_VERSION,
    @SerialName("max_blob_bytes")
    val maxBlobBytes: Long = MAX_BLOB_BYTES,
    @SerialName("presigned_blobs")
    val presignedBlobs: Boolean = false,
    @SerialName("sse_enabled")
    val sseEnabled: Boolean = true,
)

object SyncErrorCode {
    const val WRITER_ROLE_REQUIRED = "WRITER_ROLE_REQUIRED"
    const val STALE_WRITER_EPOCH = "STALE_WRITER_EPOCH"
    const val SEQ_GAP = "SEQ_GAP"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val INVALID_TOKEN = "INVALID_TOKEN"
    const val EXPIRED = "EXPIRED"
    const val NOT_FOUND = "NOT_FOUND"
    const val CONFLICT = "CONFLICT"
    const val BAD_REQUEST = "BAD_REQUEST"
    const val HASH_MISMATCH = "HASH_MISMATCH"
    const val OVERLOADED = "OVERLOADED"
    const val UPDATE_APP = "UPDATE_APP"
}

@Serializable
data class SyncErrorBody(
    val error: String,
    val detail: String? = null,
    @SerialName("expected_seq")
    val expectedSeq: Long? = null,
    @SerialName("current_epoch")
    val currentEpoch: Long? = null,
)

@Serializable
enum class DeviceRole {
    @SerialName("WRITER")
    WRITER,

    @SerialName("READER")
    READER,

    @SerialName("SERVICE_READER")
    SERVICE_READER,
}

@Serializable
data class DeviceInfo(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("vault_id")
    val vaultId: String,
    @SerialName("device_name")
    val deviceName: String,
    val role: DeviceRole,
    @SerialName("last_seen_at")
    val lastSeenAt: Long,
    @SerialName("created_at")
    val createdAt: Long,
    @SerialName("revoked_at")
    val revokedAt: Long = 0L,
)

@Serializable
data class DeviceListResponse(
    @SerialName("vault_id")
    val vaultId: String,
    @SerialName("active_writer_device_id")
    val activeWriterDeviceId: String? = null,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("head_seq")
    val headSeq: Long,
    @SerialName("source_seq")
    val sourceSeq: Long,
    val devices: List<DeviceInfo>,
)

@Serializable
data class RevokeDeviceRequest(
    @SerialName("device_id")
    val deviceId: String,
)

@Serializable
data class HandoffRequest(
    @SerialName("target_device_id")
    val targetDeviceId: String,
    @SerialName("expected_epoch")
    val expectedEpoch: Long,
    @SerialName("final_seq")
    val finalSeq: Long,
)

@Serializable
data class PromoteWriterRequest(
    @SerialName("target_device_id")
    val targetDeviceId: String,
    val force: Boolean = false,
    @SerialName("expected_epoch")
    val expectedEpoch: Long? = null,
)

@Serializable
data class EpochTransitionResponse(
    @SerialName("vault_id")
    val vaultId: String,
    @SerialName("active_writer_device_id")
    val activeWriterDeviceId: String,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("head_seq")
    val headSeq: Long,
)

// ---------------------------------------------------------------------------------------
// Setup & Pairing
// ---------------------------------------------------------------------------------------

@Serializable
data class SetupClaimRequest(
    @SerialName("setup_id")
    val setupId: String,
    @SerialName("setup_secret")
    val setupSecret: String,
    @SerialName("device_name")
    val deviceName: String,
)

@Serializable
data class SetupClaimResponse(
    @SerialName("tenant_id")
    val tenantId: String,
    @SerialName("vault_id")
    val vaultId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_token")
    val deviceToken: String,
    val role: DeviceRole,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("head_seq")
    val headSeq: Long,
    @SerialName("source_seq")
    val sourceSeq: Long,
)

@Serializable
data class InviteRegisterRequest(
    @SerialName("invite_handle")
    val inviteHandle: String,
    val role: DeviceRole = DeviceRole.READER,
    @SerialName("ttl_seconds")
    val ttlSeconds: Long = 600L,
    @SerialName("psk_hash")
    val pskHash: String = "",
)

@Serializable
data class InviteRegisterResponse(
    @SerialName("invite_handle")
    val inviteHandle: String,
    @SerialName("vault_id")
    val vaultId: String,
    val role: DeviceRole,
    @SerialName("expires_at")
    val expiresAt: Long,
)

@Serializable
data class InvitePostRequest(
    @SerialName("vault_id")
    val vaultId: String,
    @SerialName("invite_handle")
    val inviteHandle: String,
    @SerialName("device_name")
    val deviceName: String,
    @SerialName("request_payload")
    val requestPayload: String = "",
)

@Serializable
data class InviteMailboxResponse(
    @SerialName("invite_handle")
    val inviteHandle: String,
    val status: String,
    @SerialName("device_name")
    val deviceName: String? = null,
    @SerialName("request_payload")
    val requestPayload: String? = null,
    @SerialName("admitted_device_id")
    val admittedDeviceId: String? = null,
    @SerialName("device_token")
    val deviceToken: String? = null,
    val role: DeviceRole? = null,
    @SerialName("writer_epoch")
    val writerEpoch: Long = 0L,
    @SerialName("head_seq")
    val headSeq: Long = 0L,
    @SerialName("source_seq")
    val sourceSeq: Long = 0L,
    @SerialName("expires_at")
    val expiresAt: Long = 0L,
)

@Serializable
data class InviteAdmitRequest(
    @SerialName("invite_handle")
    val inviteHandle: String,
    val role: DeviceRole = DeviceRole.READER,
)

@Serializable
data class InviteAdmitResponse(
    @SerialName("invite_handle")
    val inviteHandle: String,
    val device: DeviceInfo,
)

@Serializable
data class InviteCancelResponse(
    @SerialName("invite_handle")
    val inviteHandle: String,
    val status: String,
)

// ---------------------------------------------------------------------------------------
// Bootstrap Snapshot
// ---------------------------------------------------------------------------------------

@Serializable
data class BootstrapDeclareRequest(
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("total_bytes")
    val totalBytes: Long,
    @SerialName("chunk_size")
    val chunkSize: Int = DEFAULT_BLOB_CHUNK_BYTES,
    @SerialName("total_chunks")
    val totalChunks: Int,
    val sha256: String,
    @SerialName("base_seq")
    val baseSeq: Long = 0L,
)

@Serializable
data class BootstrapDeclareResponse(
    @SerialName("session_id")
    val sessionId: String,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("chunk_size")
    val chunkSize: Int,
    @SerialName("total_chunks")
    val totalChunks: Int,
    @SerialName("uploaded_chunks")
    val uploadedChunks: List<Int>,
    @SerialName("expires_at")
    val expiresAt: Long,
)

@Serializable
data class BootstrapStatusResponse(
    @SerialName("session_id")
    val sessionId: String,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    val status: String,
    @SerialName("total_bytes")
    val totalBytes: Long,
    @SerialName("total_chunks")
    val totalChunks: Int,
    @SerialName("uploaded_chunks")
    val uploadedChunks: List<Int>,
    val sha256: String,
    @SerialName("published_at")
    val publishedAt: Long = 0L,
)

@Serializable
data class BootstrapPublishRequest(
    val sha256: String,
    @SerialName("head_seq")
    val headSeq: Long = 0L,
)

// ---------------------------------------------------------------------------------------
// Tail Ops & Whiteboard2 Mutation Payloads
// ---------------------------------------------------------------------------------------

@Serializable
data class VaultOpEnvelope(
    val seq: Long,
    @SerialName("op_id")
    val opId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("op_type")
    val opType: String,
    @SerialName("payload_json")
    val payloadJson: String,
    @SerialName("created_at")
    val createdAt: Long,
)

@Serializable
data class TailAppendItem(
    @SerialName("op_id")
    val opId: String,
    @SerialName("op_type")
    val opType: String,
    @SerialName("payload_json")
    val payloadJson: String,
    @SerialName("created_at")
    val createdAt: Long = 0L,
)

@Serializable
data class TailAppendRequest(
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("base_seq")
    val baseSeq: Long,
    val ops: List<TailAppendItem>,
)

@Serializable
data class AcceptedOp(
    @SerialName("op_id")
    val opId: String,
    val seq: Long,
)

@Serializable
data class TailAppendResponse(
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("head_seq")
    val headSeq: Long,
    val accepted: List<AcceptedOp>,
)

@Serializable
data class TailPullResponse(
    @SerialName("writer_epoch")
    val writerEpoch: Long,
    @SerialName("head_seq")
    val headSeq: Long,
    @SerialName("source_seq")
    val sourceSeq: Long,
    @SerialName("active_writer_device_id")
    val activeWriterDeviceId: String? = null,
    val ops: List<VaultOpEnvelope>,
    @SerialName("has_more")
    val hasMore: Boolean = false,
)

@Serializable
data class TailResolveRequest(
    @SerialName("op_ids")
    val opIds: List<String>,
)

@Serializable
data class TailResolveResponse(
    val found: Map<String, Long>,
    val absent: List<String>,
    @SerialName("head_seq")
    val headSeq: Long,
    @SerialName("writer_epoch")
    val writerEpoch: Long,
)

/** One change of the notes. Only the writer makes them, see [com.whiteboard2.db.WbOpApplier]. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("op")
sealed interface WbOpPayload {

    @Serializable
    @SerialName("upsert_notebook")
    data class UpsertNotebook(
        val id: String,
        val name: String,
        val color: String = DEFAULT_NOTEBOOK_COLOR,
        @SerialName("work_dir")
        val workDir: String = "",
        @SerialName("active_source_sha256")
        val activeSourceSha256: String = "",
        @SerialName("sort_order")
        val sortOrder: Int = 0,
        @SerialName("updated_at")
        val updatedAt: Long,
        val origin: String = "local",
        @SerialName("external_notebook_id")
        val externalNotebookId: String = "",
        @SerialName("external_synced_at")
        val externalSyncedAt: Long = 0L,
    ) : WbOpPayload

    @Serializable
    @SerialName("delete_notebook")
    data class DeleteNotebook(
        val id: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    /** A new note gets its first page with it. */
    @Serializable
    @SerialName("upsert_note")
    data class UpsertNote(
        val id: String,
        @SerialName("notebook_id")
        val notebookId: String,
        val name: String,
        val type: NoteType = NoteType.NOTE,
        @SerialName("active_page")
        val activePage: Int = 0,
        @SerialName("portrait_sheet_height")
        val portraitSheetHeight: Float = DEFAULT_PORTRAIT_SHEET_HEIGHT,
        @SerialName("sort_order")
        val sortOrder: Int = 0,
        @SerialName("updated_at")
        val updatedAt: Long,
    ) : WbOpPayload

    /** Its items stay, with the pages of its problems. Without another note nothing shows them. */
    @Serializable
    @SerialName("delete_note")
    data class DeleteNote(
        val id: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    /**
     * The marks of [item] are ignored, they have [AddMark]. A new problem gets its first page with it. No note
     * has the item before a [PutNoteItem]. Does nothing when the item was changed or deleted later than this.
     */
    @Serializable
    @SerialName("put_item")
    data class PutItem(val item: Item) : WbOpPayload

    /** Puts an item into a note, or moves it there. Does nothing when a later op did either or took it out. */
    @Serializable
    @SerialName("put_note_item")
    data class PutNoteItem(
        @SerialName("note_id")
        val noteId: String,
        @SerialName("item_id")
        val itemId: String,
        /** See [com.whiteboard2.db.Rank]. When another item has it, this one goes right after that. */
        val rank: String,
        @SerialName("updated_at")
        val updatedAt: Long,
    ) : WbOpPayload

    /** Takes an item out of a note. The item itself stays. */
    @Serializable
    @SerialName("remove_note_item")
    data class RemoveNoteItem(
        @SerialName("note_id")
        val noteId: String,
        @SerialName("item_id")
        val itemId: String,
        @SerialName("removed_at")
        val removedAt: Long,
    ) : WbOpPayload

    /** What version 2 sent for [PutItem] and [PutNoteItem], when an item was in one note, at a number. */
    @Serializable
    @SerialName("upsert_item")
    data class UpsertItemV2(val item: ItemV2) : WbOpPayload

    /** Hides the item in every note. The pages of a problem stay in the database. */
    @Serializable
    @SerialName("delete_item")
    data class DeleteItem(
        val id: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("add_mark")
    data class AddMark(val mark: Mark) : WbOpPayload

    @Serializable
    @SerialName("unlock_solution")
    data class UnlockSolution(
        @SerialName("problem_id")
        val problemId: String,
        @SerialName("unlocked_at")
        val unlockedAt: Long,
    ) : WbOpPayload

    /** Exactly one of [noteId] and [problemId] is set. */
    @Serializable
    @SerialName("upsert_page")
    data class UpsertPage(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("note_id")
        val noteId: String? = null,
        @SerialName("problem_id")
        val problemId: String? = null,
        val background: WbPaperTemplate = WbPaperTemplate.DOTS,
    ) : WbOpPayload

    /** Hides the page and moves the later ones up. [RestorePage] brings it back with its ink. */
    @Serializable
    @SerialName("delete_page")
    data class DeletePage(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    /** What version 1 sent for [DeletePage]. */
    @Serializable
    @SerialName("delete_page_at")
    data class DeletePageAt(
        @SerialName("note_id")
        val noteId: String,
        @SerialName("page_index")
        val pageIndex: Int,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("restore_page")
    data class RestorePage(
        @SerialName("page_id")
        val pageId: String,
    ) : WbOpPayload

    @Serializable
    @SerialName("clear_page")
    data class ClearPage(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("add_strokes")
    data class AddStrokes(
        @SerialName("page_id")
        val pageId: String,
        val strokes: List<WbStroke>,
        @SerialName("start_z_order")
        val startZOrder: Int = 0,
    ) : WbOpPayload

    @Serializable
    @SerialName("erase_strokes")
    data class EraseStrokes(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("stroke_ids")
        val strokeIds: List<String>,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("upsert_page_image")
    data class UpsertPageImage(
        @SerialName("page_id")
        val pageId: String,
        val image: WbImage,
        @SerialName("z_order")
        val zOrder: Int = 0,
    ) : WbOpPayload

    @Serializable
    @SerialName("update_page_image")
    data class UpdatePageImage(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("image_id")
        val imageId: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    ) : WbOpPayload

    @Serializable
    @SerialName("delete_page_image")
    data class DeletePageImage(
        @SerialName("page_id")
        val pageId: String,
        @SerialName("image_id")
        val imageId: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("upsert_source")
    data class UpsertSource(
        @SerialName("notebook_id")
        val notebookId: String,
        val source: Source,
    ) : WbOpPayload

    @Serializable
    @SerialName("delete_source")
    data class DeleteSource(
        @SerialName("notebook_id")
        val notebookId: String,
        val sha256: String,
        @SerialName("deleted_at")
        val deletedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("set_active_source")
    data class SetActiveSource(
        @SerialName("notebook_id")
        val notebookId: String,
        val sha256: String,
        @SerialName("updated_at")
        val updatedAt: Long,
    ) : WbOpPayload

    @Serializable
    @SerialName("update_source_progress")
    data class UpdateSourceProgress(
        @SerialName("notebook_id")
        val notebookId: String,
        val sha256: String,
        @SerialName("last_page")
        val lastPage: Int,
        @SerialName("recent_pages")
        val recentPages: List<Int>,
    ) : WbOpPayload

    /** Every field is one change of its own. [activePage], [workedAt] and [pageHeight] are about [docId]. */
    @Serializable
    @SerialName("set_active_state")
    data class SetActiveState(
        @SerialName("active_notebook_id")
        val activeNotebookId: String? = null,
        @SerialName("active_note_id")
        val activeNoteId: String? = null,
        val theme: String? = null,
        /** A note or a problem. */
        @SerialName("doc_id")
        val docId: String? = null,
        @SerialName("active_page")
        val activePage: Int? = null,
        /** When its pages last changed. */
        @SerialName("worked_at")
        val workedAt: Long? = null,
        /** Only for a problem. A note has it in [UpsertNote]. */
        @SerialName("page_height")
        val pageHeight: Float? = null,
    ) : WbOpPayload
}

/** See [WbOpPayload.UpsertItemV2]. */
@Serializable
data class ItemV2(
    val id: String,
    @SerialName("note_id")
    val noteId: String,
    val type: ItemType,
    val title: String,
    val body: String,
    val reference: String = "",
    @SerialName("source_sha256")
    val sourceSha256: String = "",
    @SerialName("source_page")
    val sourcePage: Int = 0,
    val position: Int = 0,
    @SerialName("created_at")
    val createdAt: Long = 0L,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    val solution: String = "",
    @SerialName("solution_unlocked_at")
    val solutionUnlockedAt: Long = 0L,
)

/** Reads an op of this version or an older one, which a device may have stored before it was updated. */
fun decodeWbOp(payloadJson: String): WbOpPayload {
    val json = InternetSyncJson.parseToJsonElement(payloadJson).jsonObject
    return InternetSyncJson.decodeFromJsonElement(WbOpPayload.serializer(), upgradeOpV1(json))
}

private val PAGE_OPS_V1 = setOf(
    "upsert_page", "clear_page", "add_strokes", "erase_strokes",
    "upsert_page_image", "update_page_image", "delete_page_image",
)

private fun upgradeOpV1(json: JsonObject): JsonObject {
    fun text(key: String): String? = (json[key] as? JsonPrimitive)?.contentOrNull
    fun changed(op: String, drop: Set<String>, vararg set: Pair<String, JsonElement?>) = JsonObject(
        json.filterKeys { it !in drop } + ("op" to JsonPrimitive(op)) +
            set.mapNotNull { (key, value) -> value?.let { key to it } },
    )
    val op = text("op") ?: return json
    val section = text("section_id")
    return when {
        op == "upsert_section" -> changed(
            "upsert_note", setOf("tag", "course_ref"),
            "type" to JsonPrimitive(text("tag")?.takeIf { it == "quiz" || it == "review" } ?: "note"),
        )
        op == "delete_section" -> changed("delete_note", emptySet())
        op == "delete_page" && section != null ->
            changed("delete_page_at", setOf("section_id"), "note_id" to JsonPrimitive(section))
        op in PAGE_OPS_V1 && section != null -> changed(
            op, setOf("section_id", "problem_id", "scratch"),
            "page_id" to JsonPrimitive(uniquePageId(section, text("page_id").orEmpty())),
            "note_id" to if (op == "upsert_page") JsonPrimitive(section) else null,
        )
        op == "set_active_state" && (section != null || "active_section_id" in json) -> changed(
            op, setOf("section_id", "active_section_id"),
            "doc_id" to json["section_id"], "active_note_id" to json["active_section_id"],
        )
        else -> json
    }
}

// ---------------------------------------------------------------------------------------
// What the hub adds for the AI: notebooks, sources and items. Never strokes.
// ---------------------------------------------------------------------------------------

@Serializable
enum class SourceOpType {
    @SerialName("CREATE_NOTEBOOK")
    CREATE_NOTEBOOK,

    @SerialName("ATTACH_SOURCE")
    ATTACH_SOURCE,

    /** Carries [SourceOpEnvelope.change]. */
    @SerialName("CHANGE")
    CHANGE,
}

/** The changes the hub may send to the writer. The writer applies one and then sends it as its own. */
fun mayHubSend(change: WbOpPayload): Boolean = when (change) {
    is WbOpPayload.UpsertNote,
    is WbOpPayload.PutItem,
    is WbOpPayload.PutNoteItem,
    is WbOpPayload.RemoveNoteItem,
    is WbOpPayload.UpsertItemV2,
    is WbOpPayload.DeleteItem,
    is WbOpPayload.AddMark,
    is WbOpPayload.UnlockSolution,
    -> true
    else -> false
}

@Serializable
data class SourceOpEnvelope(
    @SerialName("source_seq")
    val sourceSeq: Long,
    @SerialName("op_id")
    val opId: String,
    @SerialName("op_type")
    val opType: SourceOpType,
    @SerialName("notebook_id")
    val notebookId: String,
    val name: String = "",
    val color: String = DEFAULT_NOTEBOOK_COLOR,
    val sha256: String = "",
    val filename: String = "",
    val kind: String = "pdf",
    @SerialName("page_count")
    val pageCount: Int = 0,
    val origin: String = "mcp",
    @SerialName("external_source_id")
    val externalSourceId: String = "",
    @SerialName("external_url")
    val externalUrl: String = "",
    @SerialName("created_at")
    val createdAt: Long,
    /** Only for [SourceOpType.CHANGE]. See [mayHubSend]. */
    val change: WbOpPayload? = null,
)

@Serializable
data class SourcePullResponse(
    @SerialName("source_seq")
    val sourceSeq: Long,
    val ops: List<SourceOpEnvelope>,
    @SerialName("has_more")
    val hasMore: Boolean = false,
)

@Serializable
data class SourceCreateNotebookRequest(
    @SerialName("notebook_id")
    val notebookId: String,
    val name: String,
    val color: String = DEFAULT_NOTEBOOK_COLOR,
    val origin: String = "mcp",
)

@Serializable
data class SourceAttachRequest(
    @SerialName("notebook_id")
    val notebookId: String,
    val sha256: String,
    val filename: String,
    val kind: String = "pdf",
    @SerialName("page_count")
    val pageCount: Int = 0,
    val origin: String = "mcp",
    @SerialName("external_source_id")
    val externalSourceId: String = "",
    @SerialName("external_url")
    val externalUrl: String = "",
)

// ---------------------------------------------------------------------------------------
// Blobs
// ---------------------------------------------------------------------------------------

@Serializable
data class BlobDeclareRequest(
    val sha256: String,
    @SerialName("content_type")
    val contentType: String,
    @SerialName("total_bytes")
    val totalBytes: Long,
    @SerialName("chunk_size")
    val chunkSize: Int = DEFAULT_BLOB_CHUNK_BYTES,
    @SerialName("total_chunks")
    val totalChunks: Int,
)

@Serializable
data class BlobDeclareResponse(
    val sha256: String,
    @SerialName("already_complete")
    val alreadyComplete: Boolean,
    @SerialName("chunk_size")
    val chunkSize: Int,
    @SerialName("total_chunks")
    val totalChunks: Int,
    @SerialName("uploaded_chunks")
    val uploadedChunks: List<Int>,
    @SerialName("upload_url")
    val uploadUrl: String? = null,
)

@Serializable
data class BlobStatusResponse(
    val sha256: String,
    val status: String,
    @SerialName("content_type")
    val contentType: String,
    @SerialName("total_bytes")
    val totalBytes: Long,
    @SerialName("total_chunks")
    val totalChunks: Int,
    @SerialName("uploaded_chunks")
    val uploadedChunks: List<Int>,
)

@Serializable
data class BlobCompleteRequest(
    val sha256: String,
)

// ---------------------------------------------------------------------------------------
// SSE Events
// ---------------------------------------------------------------------------------------

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("event")
sealed interface SyncSseEvent {

    @Serializable
    @SerialName("head")
    data class Head(
        @SerialName("writer_epoch")
        val writerEpoch: Long,
        @SerialName("head_seq")
        val headSeq: Long,
        @SerialName("writer_device_id")
        val writerDeviceId: String? = null,
    ) : SyncSseEvent

    @Serializable
    @SerialName("source_head")
    data class SourceHead(
        @SerialName("source_seq")
        val sourceSeq: Long,
    ) : SyncSseEvent

    @Serializable
    @SerialName("epoch_change")
    data class EpochChange(
        @SerialName("writer_epoch")
        val writerEpoch: Long,
        @SerialName("active_writer_device_id")
        val activeWriterDeviceId: String? = null,
        @SerialName("head_seq")
        val headSeq: Long,
    ) : SyncSseEvent
}

// ---------------------------------------------------------------------------------------
// Compact QR / Token Codec (modeled on Aven invitation_text.rs)
// ---------------------------------------------------------------------------------------

enum class InvitationKind(val code: Byte, val secretLen: Int) {
    SETUP(1, 64),
    DEVICE(2, 96);

    companion object {
        fun ofPrefix(text: String): InvitationKind? {
            val trimmed = text.trim()
            return when {
                trimmed.length >= InvitationCodec.DEVICE_PREFIX.length &&
                    trimmed.substring(0, InvitationCodec.DEVICE_PREFIX.length)
                        .equals(InvitationCodec.DEVICE_PREFIX, ignoreCase = true) -> DEVICE
                trimmed.startsWith(InvitationCodec.SETUP_PREFIX) -> SETUP
                else -> null
            }
        }
    }
}

class DecodedInvitation(
    val kind: InvitationKind,
    val server: String,
    val secret: ByteArray,
) {
    val setupIdHex: String
        get() {
            require(kind == InvitationKind.SETUP) { "Not a setup invitation" }
            return secret.copyOfRange(0, 32).toHexString()
        }

    val setupSecretHex: String
        get() {
            require(kind == InvitationKind.SETUP) { "Not a setup invitation" }
            return secret.copyOfRange(32, 64).toHexString()
        }

    val vaultIdHex: String
        get() {
            require(kind == InvitationKind.DEVICE) { "Not a device invitation" }
            return secret.copyOfRange(0, 32).toHexString()
        }

    val inviteHandleHex: String
        get() {
            require(kind == InvitationKind.DEVICE) { "Not a device invitation" }
            return secret.copyOfRange(32, 64).toHexString()
        }

    val pskHex: String
        get() {
            require(kind == InvitationKind.DEVICE) { "Not a device invitation" }
            return secret.copyOfRange(64, 96).toHexString()
        }

    override fun toString(): String = "DecodedInvitation([REDACTED])"
}

object InvitationCodec {
    const val SETUP_PREFIX = "wb2-setup:"
    const val DEVICE_PREFIX = "WB2:"
    private const val VERSION: Byte = 1
    private const val MAX_SERVER_BYTES = 255
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val UrlSafeNoPad = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun encode(kind: InvitationKind, server: String, secret: ByteArray): String {
        val serverBytes = validateOrigin(server).encodeToByteArray()
        require(secret.size == kind.secretLen) {
            "Secret must be ${kind.secretLen} bytes for $kind, got ${secret.size}"
        }
        val payload = ByteArray(3 + serverBytes.size + secret.size)
        payload[0] = VERSION
        payload[1] = kind.code
        payload[2] = serverBytes.size.toByte()
        serverBytes.copyInto(payload, 3)
        secret.copyInto(payload, 3 + serverBytes.size)
        return when (kind) {
            InvitationKind.SETUP -> SETUP_PREFIX + UrlSafeNoPad.encode(payload)
            InvitationKind.DEVICE -> DEVICE_PREFIX + base32Encode(payload)
        }
    }

    fun encodeSetupHex(server: String, setupIdHex: String, setupSecretHex: String): String {
        val id = setupIdHex.hexToByteArray()
        val sec = setupSecretHex.hexToByteArray()
        require(id.size == 32 && sec.size == 32) { "Setup id/secret must each be 32 bytes (64 hex chars)" }
        return encode(InvitationKind.SETUP, server, id + sec)
    }

    fun encodeDeviceHex(server: String, vaultIdHex: String, inviteHandleHex: String, pskHex: String): String {
        val v = vaultIdHex.hexToByteArray()
        val h = inviteHandleHex.hexToByteArray()
        val p = pskHex.hexToByteArray()
        require(v.size == 32 && h.size == 32 && p.size == 32) {
            "Device invite vaultId/handle/psk must each be 32 bytes (64 hex chars)"
        }
        return encode(InvitationKind.DEVICE, server, v + h + p)
    }

    fun decode(text: String): DecodedInvitation? {
        val kind = InvitationKind.ofPrefix(text) ?: return null
        val trimmed = text.trim()
        val prefixLen = when (kind) {
            InvitationKind.SETUP -> SETUP_PREFIX.length
            InvitationKind.DEVICE -> DEVICE_PREFIX.length
        }
        val encoded = trimmed.substring(prefixLen)
        val maxPayload = 3 + MAX_SERVER_BYTES + InvitationKind.DEVICE.secretLen
        val maxEncoded = ((maxPayload + 4) / 5) * 8
        if (encoded.isEmpty() || encoded.length > maxEncoded) return null

        val payload = when (kind) {
            InvitationKind.DEVICE -> base32Decode(encoded.uppercase()) ?: return null
            InvitationKind.SETUP -> {
                if (encoded.any { it == '=' || it == '+' || it == '/' || it.isWhitespace() }) return null
                runCatching { UrlSafeNoPad.decode(encoded) }.getOrNull() ?: return null
            }
        }
        if (payload.size < 3) return null
        if (payload[0] != VERSION || payload[1] != kind.code) return null
        val serverLen = payload[2].toInt() and 0xFF
        if (payload.size != 3 + serverLen + kind.secretLen) return null

        val server = payload.copyOfRange(3, 3 + serverLen).decodeToString()
        if (!isValidOrigin(server)) return null
        val secret = payload.copyOfRange(3 + serverLen, payload.size)
        return DecodedInvitation(kind, server, secret)
    }

    fun validateOrigin(server: String): String {
        require(isValidOrigin(server)) { "Invalid sync server origin: '$server'" }
        return server
    }

    fun isValidOrigin(server: String): Boolean {
        val bytes = server.encodeToByteArray()
        if (bytes.isEmpty() || bytes.size > MAX_SERVER_BYTES) return false
        val rest = when {
            server.startsWith("https://") -> server.removePrefix("https://")
            server.startsWith("http://") -> server.removePrefix("http://")
            else -> return false
        }
        if (rest.isEmpty()) return false
        if (rest.any { it == '/' || it == '?' || it == '#' || it == '@' || it.isWhitespace() }) return false
        return true
    }

    private fun base32Encode(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(BASE32_ALPHABET[(buffer ushr bits) and 31])
            }
        }
        if (bits > 0) {
            sb.append(BASE32_ALPHABET[(buffer shl (5 - bits)) and 31])
        }
        return sb.toString()
    }

    private fun base32Decode(text: String): ByteArray? {
        val rem = text.length % 8
        if (rem == 1 || rem == 3 || rem == 6) return null
        val out = ByteArray((text.length * 5) / 8)
        var outIdx = 0
        var buffer = 0
        var bits = 0
        for (ch in text) {
            val value = BASE32_ALPHABET.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = (buffer ushr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (buffer != 0) return null
        return out
    }
}
