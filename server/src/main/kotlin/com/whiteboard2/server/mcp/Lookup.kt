package com.whiteboard2.server.mcp

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.Source

internal class FoundNote(val notebook: Notebook, val note: NoteMeta)

/** An item in one of its notes. */
internal class FoundItem(
    val notebook: Notebook,
    val note: NoteMeta,
    val item: ItemMeta,
    /** The other notes that have it. */
    val alsoIn: List<NoteMeta> = emptyList(),
)

/** Finds what the AI names by id or by name. A name that fits several is an error that lists them. */
internal class Lookup(val manifest: NotebookManifest) {
    private val activeFirst = manifest.notebooks.sortedByDescending { it.id == manifest.activeNotebookId }

    /** The active notebook when [query] is null. */
    fun notebook(query: String?): Notebook {
        check(manifest.notebooks.isNotEmpty()) { "There are no notebooks yet. The tablet hasn't synced, or make one with wb_create_notebook." }
        if (query == null) return activeFirst.first()
        return pick("notebook", query, manifest.notebooks, { it.id }, { it.name }) { "" }
    }

    /** The open note when [query] is null, or the first note of [notebook]. */
    fun note(notebook: String?, query: String?): FoundNote {
        if (query != null) {
            return pick("note", query, notes(notebook), { it.note.id }, { it.note.name }) { "in ${it.notebook.name}" }
        }
        val found = notebook(notebook)
        val note = found.notes.firstOrNull { it.id == manifest.activeNoteId } ?: found.notes.firstOrNull()
        return FoundNote(found, requireNotNull(note) { "The notebook '${found.name}' has no notes" })
    }

    /** All notes, or those of one notebook. */
    fun notes(notebook: String? = null, type: NoteType? = null): List<FoundNote> =
        (if (notebook != null) listOf(notebook(notebook)) else activeFirst)
            .flatMap { nb -> nb.notes.map { FoundNote(nb, it) } }
            .filter { type == null || it.note.type == type }

    fun note(query: String, type: NoteType): FoundNote =
        pick(type.dbValue, query, notes(type = type), { it.note.id }, { it.note.name }) { "in ${it.notebook.name}" }

    fun item(type: ItemType, query: String, notebook: String? = null, note: String? = null): FoundItem {
        val notes = if (note != null) listOf(note(notebook, note)) else notes(notebook)
        return pick(type.dbValue, query, items(notes).filter { it.item.type == type }, { it.item.id }, { it.item.title }, ::placeOf)
    }

    /** The items of [notes], each once: with the first of these notes that has it. */
    fun items(notes: List<FoundNote>): List<FoundItem> = notes.flatMap { n -> n.note.items.map { n to it } }
        .distinctBy { (_, item) -> item.id }
        .map { (n, item) -> FoundItem(n.notebook, n.note, item, allNotes.filter { it.id != n.note.id && it.items.any { other -> other.id == item.id } }) }

    private val allNotes = manifest.notebooks.flatMap { it.notes }

    /** The id of a problem or explanation, also of one of [withoutNote]. */
    fun itemId(query: String, withoutNote: List<Item>): String {
        val all = items(notes(null)).map { Triple(it.item.id, it.item.title, placeOf(it)) } +
            withoutNote.map { Triple(it.id, it.title, "in no note") }
        return pick("problem or explanation", query, all, { it.first }, { it.second }) { it.third }.first
    }

    private fun placeOf(found: FoundItem) = "in ${found.notebook.name}, ${found.note.name}"

    /** The active source of the active notebook when both are null. A part of the file name is enough. */
    fun source(notebook: String?, query: String?): Pair<Notebook, Source> {
        if (query == null) {
            val nb = notebook(notebook)
            return nb to requireNotNull(nb.activeSource) { "The notebook '${nb.name}' has no sources" }
        }
        val all = (if (notebook != null) listOf(notebook(notebook)) else activeFirst).flatMap { nb -> nb.sources.map { nb to it } }
            .distinctBy { it.second.sha256 }
        val exact = all.filter { it.second.sha256.equals(query, ignoreCase = true) || it.second.name.equals(query, ignoreCase = true) }
        val isHexPrefix = query.length >= 8 && query.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        val fits = exact.ifEmpty {
            all.filter { it.second.name.contains(query, ignoreCase = true) || (isHexPrefix && it.second.sha256.startsWith(query, ignoreCase = true)) }
        }
        return one("source", query, fits, all) { "${it.second.sha256} (${it.second.name}, in ${it.first.name})" }
    }

    private fun <T> pick(kind: String, query: String, all: List<T>, id: (T) -> String, name: (T) -> String, place: (T) -> String): T {
        all.firstOrNull { id(it) == query }?.let { return it }
        val fits = all.filter { name(it).trim().equals(query.trim(), ignoreCase = true) }
        return one(kind, query, fits, all) { "${id(it)} (${listOf(name(it), place(it)).filter(String::isNotEmpty).joinToString(", ")})" }
    }

    private fun <T> one(kind: String, query: String, fits: List<T>, all: List<T>, describe: (T) -> String): T {
        fits.singleOrNull()?.let { return it }
        fun list(some: List<T>) = some.take(MAX_LISTED).joinToString("; ", transform = describe)
        require(fits.isEmpty()) { "'$query' fits ${fits.size} ${plural(kind)}. Give the id of one: ${list(fits)}" }
        throw IllegalArgumentException(
            "No $kind is called '$query'. " + if (all.isEmpty()) "There are no ${plural(kind)} here." else "There are: ${list(all)}",
        )
    }

    private fun plural(kind: String) = if (kind == NoteType.QUIZ.dbValue) "quizzes" else kind + "s"

    private companion object {
        const val MAX_LISTED = 20
    }
}
