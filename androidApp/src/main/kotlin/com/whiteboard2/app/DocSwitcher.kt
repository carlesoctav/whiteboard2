package com.whiteboard2.app

import com.whiteboard2.app.ink.InkDocument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the canvas shows: a note, or a problem of that note. */
data class DocKey(val notebookId: String, val noteId: String, val problemId: String? = null) {
    val docId: String get() = problemId ?: noteId
}

data class DocumentLoad(val key: DocKey, val document: InkDocument)

/**
 * Changes what the canvas shows without losing ink. Only for the main thread.
 *
 * The user can write until the moment the canvas takes the next document, so there are two keys:
 * [wanted] is what was opened last, [shown] is whose pages are on the canvas. Ink always belongs to
 * [shown]. [load] must read the database after every change that the canvas has sent.
 */
class DocSwitcher(
    private val commitInk: () -> Unit,
    private val load: suspend (docId: String) -> InkDocument?,
) {
    var wanted: DocKey? = null
        private set
    var shown: DocKey? = null
        private set
    private var generation: Long = 0L

    private val _next = MutableStateFlow<DocumentLoad?>(null)

    /** The document that the canvas must take now. It then calls [take]. */
    val next: StateFlow<DocumentLoad?> = _next.asStateFlow()

    /** False when there is no such note or problem (any more). */
    suspend fun open(key: DocKey): Boolean {
        commitInk()
        val gen = ++generation
        wanted = key
        // The canvas still has it, with ink that may be newer than what a load would find.
        if (shown?.docId == key.docId) {
            shown = key
            _next.value = null
            return true
        }
        _next.value = null
        val document = load(key.docId)
        if (generation != gen) return true // Something else was opened or reloaded in the meantime.
        if (document == null) {
            wanted = shown
            return false
        }
        _next.value = DocumentLoad(key, document)
        return true
    }

    /**
     * Reads the wanted document once more, because the canvas is new or a change came while it was on
     * its way. Does nothing once the canvas shows it: a load could then be older than the ink there.
     */
    suspend fun reload() {
        val key = wanted ?: return
        if (shown?.docId == key.docId) return
        val gen = ++generation
        commitInk()
        val document = load(key.docId) ?: return
        if (generation == gen && shown?.docId != key.docId) _next.value = DocumentLoad(key, document)
    }

    /**
     * Gives [load] to the canvas, unless something else is wanted by now. [showOnCanvas] first commits
     * the ink that is still wet, which belongs to the old document, so [shown] changes after it.
     */
    fun take(load: DocumentLoad, showOnCanvas: (InkDocument) -> Unit): Boolean {
        if (_next.value !== load || load.key != wanted) return false
        showOnCanvas(load.document)
        shown = load.key
        _next.value = null
        return true
    }

    /** The canvas is gone. The next one needs a [reload]. */
    fun canvasClosed() {
        shown = null
        _next.value = null
    }
}
