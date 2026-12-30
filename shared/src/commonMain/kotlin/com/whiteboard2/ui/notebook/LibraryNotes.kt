package com.whiteboard2.ui.notebook

import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.SectionMeta

/** A published course chapter. [ref] is what the `courseRef` of its notes holds. */
data class LibraryChapter(val ref: String, val title: String)

/** A card in the list of chapters: a note, or a chapter that has no note yet. */
sealed interface ChapterCard {
    data class Note(val section: SectionMeta) : ChapterCard
    data class Unopened(val chapter: LibraryChapter) : ChapterCard
}

/**
 * The course part of a notebook, in the order of [chapters]: each chapter, then its quiz and reviews.
 * Course notes of unknown chapters come last.
 */
fun chapterCards(notebook: Notebook, chapters: List<LibraryChapter>): List<ChapterCard> {
    val tagOrder = listOf(NoteTag.CHAPTER, NoteTag.QUIZ, NoteTag.REVIEW)
    val notes = notebook.sections.filter { it.tag.isNotBlank() }
        .sortedBy { note -> tagOrder.indexOf(note.tag).let { if (it < 0) tagOrder.size else it } }
    val known = chapters.flatMap { chapter ->
        val own = notes.filter { it.courseRef == chapter.ref }
        val unopened = if (own.any { it.tag == NoteTag.CHAPTER }) emptyList() else listOf(ChapterCard.Unopened(chapter))
        unopened + own.map(ChapterCard::Note)
    }
    val refs = chapters.mapTo(HashSet()) { it.ref }
    return known + notes.filter { it.courseRef !in refs }.map(ChapterCard::Note)
}

/** The word shown for a note's tag, or null for an ordinary note. */
fun noteTagLabel(tag: String): String? = when (tag) {
    "" -> null
    NoteTag.CHAPTER -> "Chapter"
    NoteTag.QUIZ -> "Quiz"
    NoteTag.REVIEW -> "Review"
    else -> tag.replaceFirstChar { it.uppercase() }
}
