package com.whiteboard2.app.course

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.model.Source
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Course blobs on this tablet, one JSON file per sha256. They are kept apart from the PDFs, so
 * nothing that looks for a PDF can find them. A blob never changes, so it is parsed only once.
 */
class CourseFiles(private val dir: File) {
    private val chapters = ConcurrentHashMap<String, CourseChapter>()
    private val checks = ConcurrentHashMap<String, CourseCheck>()

    fun file(sha256: String): File = File(dir, "$sha256.json")

    /** Null when the blob isn't here or can't be read. */
    fun chapter(sha256: String): CourseChapter? = read(sha256, chapters, CourseChapter::fromJson)

    fun check(sha256: String): CourseCheck? = read(sha256, checks, CourseCheck::fromJson)

    fun isReadable(sha256: String, kind: String): Boolean =
        if (kind == KIND_COURSE_CHAPTER) chapter(sha256) != null else check(sha256) != null

    private fun <T : Any> read(sha256: String, cache: ConcurrentHashMap<String, T>, parse: (String) -> T): T? {
        cache[sha256]?.let { return it }
        val file = file(sha256)
        if (!file.isFile) return null
        return try {
            parse(file.readText()).also { cache[sha256] = it }
        } catch (_: IllegalArgumentException) { // malformed JSON or missing fields
            null
        } catch (_: IOException) {
            null
        }
    }
}

/**
 * The message for a course blob that just arrived, or null when this tablet already had it.
 * [before] are the notebook's sources until now.
 */
fun courseArrivalMessage(files: CourseFiles, before: List<Source>, kind: String, sha256: String, externalSourceId: String): String? {
    if (before.any { it.sha256 == sha256 }) return null
    if (kind == KIND_COURSE_CHAPTER) {
        val title = plainTitle(files.chapter(sha256)?.title ?: return null)
        val known = before.any { it.kind == kind && it.externalSourceId == externalSourceId }
        return if (known) "Chapter updated: $title" else "New chapter: $title"
    }
    // The hub removes a chapter by putting an empty check in its place.
    val replaced = before.firstOrNull { it.kind == KIND_COURSE_CHAPTER && it.externalSourceId == externalSourceId }
    if (replaced != null) return "Chapter removed: ${plainTitle(files.chapter(replaced.sha256)?.title ?: replaced.name)}"
    val check = files.check(sha256) ?: return null
    if (check.sectionId.isBlank()) return null
    return "Claude checked your work: ${check.results.count { it.solved }} of ${check.results.size} solved"
}
