package com.whiteboard2.app.course

import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.checkSourceId
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.ui.notebook.LibraryChapter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The notebooks and which note is open. */
data class OpenNote(val notebooks: List<Notebook>, val notebookId: String, val sectionId: String) {
    val notebook: Notebook? get() = notebooks.firstOrNull { it.id == notebookId }
    val section: SectionMeta? get() = notebook?.sections?.firstOrNull { it.id == sectionId }
}

/**
 * Joins what the course screens show: chapters and checks from the sources of a notebook, and ink
 * from the database. It follows the app state, so a chapter or check that syncs in shows by itself.
 */
class CourseController(
    private val store: AndroidWhiteboardStore,
    private val files: CourseFiles,
    openNote: Flow<OpenNote>,
    scope: CoroutineScope,
    dbDispatcher: CoroutineDispatcher,
) {
    private data class SectionPages(val sectionId: String = "", val pages: List<ScratchPage> = emptyList())

    private val open = openNote.distinctUntilChanged()
    private val sectionPages = MutableStateFlow(SectionPages())

    /** Published chapters of each notebook, in course order. */
    val libraryChapters: StateFlow<Map<String, List<LibraryChapter>>> = open
        .map { it.notebooks }
        .distinctUntilChanged()
        .map { notebooks ->
            notebooks.associate { it.id to libraryChapters(it, files::chapter) }.filterValues { it.isNotEmpty() }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** The open note when it belongs to a course, else null. */
    val note: StateFlow<CourseNote?> = combine(open, sectionPages) { open, pages ->
        val notebook = open.notebook
        val section = open.section
        if (notebook == null || section == null || section.tag.isBlank()) {
            null
        } else {
            courseNote(
                notebook = notebook,
                section = section,
                pages = if (pages.sectionId == section.id) pages.pages else emptyList(),
                readChapter = files::chapter,
                readCheck = files::check,
                removedChapter = { store.removedChapterSha(notebook.id, section.courseRef) },
            )
        }
    }
        .flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        store.onPagesChanged = ::onPagesChanged
        scope.launch(dbDispatcher) {
            open.map { state -> state.section?.takeIf { it.tag.isNotBlank() }?.id.orEmpty() }
                .distinctUntilChanged()
                .collect { sectionId ->
                    sectionPages.value =
                        if (sectionId.isEmpty()) SectionPages() else SectionPages(sectionId, store.scratchPages(sectionId))
                }
        }
    }

    /** Only the first stroke on a page changes anything here, so writing costs no extra query. */
    private fun onPagesChanged(sectionId: String, strokesAddedAt: Int?) {
        val current = sectionPages.value
        if (current.sectionId != sectionId) return
        if (strokesAddedAt != null && current.pages.getOrNull(strokesAddedAt)?.hasInk == true) return
        sectionPages.value = SectionPages(sectionId, store.scratchPages(sectionId))
    }
}

fun libraryChapters(notebook: Notebook, readChapter: (String) -> CourseChapter?): List<LibraryChapter> =
    notebook.sources
        .filter { it.kind == KIND_COURSE_CHAPTER }
        .mapNotNull { source -> readChapter(source.sha256)?.let { source.externalSourceId to it } }
        .sortedWith(compareBy({ it.second.courseId }, { it.second.order }, { it.second.title }))
        .map { (ref, chapter) -> LibraryChapter(ref, plainTitle(chapter.title)) }

fun courseNote(
    notebook: Notebook,
    section: SectionMeta,
    pages: List<ScratchPage>,
    readChapter: (String) -> CourseChapter?,
    readCheck: (String) -> CourseCheck?,
    /** The sha256 of a chapter that was removed. Only asked when the note has no chapter. */
    removedChapter: () -> String? = { null },
): CourseNote {
    // "course/<course id>/": kps of other courses in this notebook must not count.
    val course = section.courseRef.substringBeforeLast('/') + "/"
    val chapters = notebook.sources
        .filter { it.kind == KIND_COURSE_CHAPTER && it.externalSourceId.startsWith(course) }
        .mapNotNull { source -> readChapter(source.sha256)?.let { source.externalSourceId to it } }
        .toMap()
    val removed = if (section.courseRef in chapters) null else removedChapter()?.let(readChapter)
    val checks = notebook.sources
        .filter { it.kind == KIND_COURSE_CHECK }
        .mapNotNull { source -> readCheck(source.sha256)?.let { source.externalSourceId to it } }
    val own = checkSourceId(section.id, "")
    return CourseNote(
        sectionId = section.id,
        name = section.name,
        tag = section.tag,
        chapter = chapters[section.courseRef] ?: removed,
        pages = pages,
        checks = checks.filter { (id, _) -> id.startsWith(own) }.associate { (id, check) -> id.removePrefix(own) to check },
        passedKps = checks.map { it.second }
            .filter { it.passed && it.scopeId != QUIZ_SCOPE && it.chapterSourceId.startsWith(course) }
            .mapTo(HashSet()) { it.scopeId },
        kpTitles = (chapters.values + listOfNotNull(removed)).flatMap { it.kps }.associate { it.id to it.title },
        isRemoved = removed != null,
    )
}
