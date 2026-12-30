package com.whiteboard2.server.course

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseMeta
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.ProblemUse
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.exampleRef
import com.whiteboard2.course.figureIdsIn
import com.whiteboard2.course.figureRef
import com.whiteboard2.server.render.sha256Hex
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * One thing to verify: a problem, a worked example (`example:<step id>`) or a figure (`figure:<id>`).
 * A figure has its caption as the question and its code as the solution.
 */
data class CourseItem(
    val id: String,
    val kind: String,
    val question: String,
    val solution: String,
    val keyPoints: List<String>,
) {
    /** Changes when anything the verifier judged changes. */
    val contentHash: String
        get() = sha256Hex(
            (listOf(question, solution) + keyPoints).joinToString("") { "${it.length}:$it" },
        )

    companion object {
        const val FIGURE = "figure"
    }
}

/** A text that shows a figure. */
class FigureUse(
    /** Such as "step ito-1" or "solution of problem ito-2". */
    val place: String,
    val text: String,
    val isSolution: Boolean,
)

/** The texts of the chapter that show the figure [id]. */
fun CourseChapter.figureUses(id: String): List<FigureUse> {
    val uses = kps.flatMap { it.steps }.flatMap {
        listOf(FigureUse("step ${it.id}", it.text, false), FigureUse("solution of step ${it.id}", it.solution, true))
    } + problems.flatMap {
        listOf(FigureUse("question of problem ${it.id}", it.question, false), FigureUse("solution of problem ${it.id}", it.solution, true))
    }
    return uses.filter { id in figureIdsIn(it.text) }
}

/**
 * Everything to verify, in the order the student meets it. Figures come first, because questions
 * depend on them. One that no page or question shows comes last, because it can give away a solution.
 */
fun CourseChapter.items(): List<CourseItem> {
    val (open, hidden) = figures.partition { figure -> figureUses(figure.id).any { !it.isSolution } }
    fun asItems(figures: List<CourseFigure>) = figures.map {
        CourseItem(figureRef(it.id), CourseItem.FIGURE, it.caption, it.code, listOf(it.kind.name, it.height.toString()))
    }
    return asItems(open) + textItems() + asItems(hidden)
}

private fun CourseChapter.textItems(): List<CourseItem> {
    val problemItems = problems.map { CourseItem(it.id, it.kind.name.lowercase(), it.question, it.solution, it.keyPoints) }
    val byId = problemItems.associateBy { it.id }
    val inSteps = kps.flatMap { kp ->
        kpSteps(kp.id).mapNotNull { step ->
            when (step.kind) {
                StepKind.READ -> null
                StepKind.EXAMPLE -> CourseItem(exampleRef(step.id), "example", step.text, step.solution, emptyList())
                StepKind.PROBLEM -> byId[step.id]
            }
        }
    }
    val later = problems.sortedBy { it.use == ProblemUse.QUIZ }.mapNotNull { byId[it.id] }
    return (inSteps + later).distinctBy { it.id }
}

@Serializable
data class ItemCheck(
    val contentHash: String,
    /** The verifier's own answer, written before seeing the solution. */
    val answer: String,
    val verified: Boolean = false,
    /** The verifier disagreed, so this answer can't be used to agree later. */
    val rejected: Boolean = false,
    val note: String = "",
    val updatedAt: Long,
)

@Serializable
data class PublishedInfo(
    val sha256: String,
    val notebookId: String,
    val publishedAt: Long,
)

@Serializable
data class ChapterState(
    val items: Map<String, ItemCheck> = emptyMap(),
    val published: PublishedInfo? = null,
) {
    /** The check of [item], if it was made for the item's present content. */
    fun checkOf(item: CourseItem): ItemCheck? = items[item.id]?.takeIf { it.contentHash == item.contentHash }

    fun isVerified(item: CourseItem): Boolean = checkOf(item)?.verified == true
}

/**
 * Draft courses as readable JSON files:
 *
 *     <root>/<vault>/<course>/course.json
 *     <root>/<vault>/<course>/chapters/<chapter>.json
 *     <root>/<vault>/<course>/state/<chapter>.json     verification and last publish
 */
class CourseStore(
    private val root: File,
    val clock: () -> Long = System::currentTimeMillis,
) {
    private val locks = ConcurrentHashMap<String, Any>()

    /** Runs [block] with the vault's courses. Calls for one vault run one at a time. */
    fun <T> withVault(vaultId: String, block: (VaultCourses) -> T): T {
        require(VAULT_ID.matches(vaultId)) { "Invalid vault id" }
        return synchronized(locks.computeIfAbsent(vaultId) { Any() }) { block(VaultCourses(File(root, vaultId))) }
    }

    private companion object {
        val VAULT_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}

class VaultCourses internal constructor(private val dir: File) {
    private fun courseDir(courseId: String) = File(dir, checkedId(courseId, "course"))

    private fun chapterFile(courseId: String, chapterId: String) =
        File(courseDir(courseId), "chapters/${checkedId(chapterId, "chapter")}.json")

    private fun stateFile(courseId: String, chapterId: String) =
        File(courseDir(courseId), "state/${checkedId(chapterId, "chapter")}.json")

    fun list(): List<CourseMeta> = dir.listFiles().orEmpty()
        .filter { CourseValidator.isValidId(it.name) && File(it, "course.json").isFile }
        .map { read(File(it, "course.json"), CourseMeta.serializer()) }
        .sortedBy { it.title.lowercase() }

    fun find(courseId: String): CourseMeta? =
        File(courseDir(courseId), "course.json").takeIf { it.isFile }?.let { read(it, CourseMeta.serializer()) }

    fun course(courseId: String): CourseMeta = find(courseId)
        ?: throw IllegalArgumentException("Course not found: $courseId. Call course_list to see the courses.")

    fun saveCourse(meta: CourseMeta) = write(File(courseDir(meta.id), "course.json"), CourseMeta.serializer(), meta)

    fun chapters(courseId: String): List<CourseChapter> = File(courseDir(courseId), "chapters").listFiles().orEmpty()
        .filter { it.isFile && it.extension == "json" }
        .map { read(it, CourseChapter.serializer()) }
        .sortedWith(compareBy({ it.order }, { it.id }))

    fun findChapter(courseId: String, chapterId: String): CourseChapter? {
        course(courseId)
        return chapterFile(courseId, chapterId).takeIf { it.isFile }?.let { read(it, CourseChapter.serializer()) }
    }

    fun chapter(courseId: String, chapterId: String): CourseChapter = findChapter(courseId, chapterId)
        ?: throw IllegalArgumentException("Chapter not found: $chapterId. Create it with course_put_chapter.")

    /** Saves the draft and forgets the checks of items whose question, solution or key points changed. */
    fun saveChapter(chapter: CourseChapter) {
        val bytes = chapter.toJson().toByteArray().size
        require(bytes <= MAX_CHAPTER_BYTES) {
            "The chapter would be $bytes bytes, more than the limit of $MAX_CHAPTER_BYTES. Split it."
        }
        write(chapterFile(chapter.courseId, chapter.id), CourseChapter.serializer(), chapter)
        val old = state(chapter.courseId, chapter.id)
        val hashes = chapter.items().associate { it.id to it.contentHash }
        val kept = old.items.filter { (id, check) -> hashes[id] == check.contentHash }
        if (kept.size != old.items.size) saveState(chapter.courseId, chapter.id, old.copy(items = kept))
    }

    fun state(courseId: String, chapterId: String): ChapterState =
        stateFile(courseId, chapterId).takeIf { it.isFile }?.let { read(it, ChapterState.serializer()) } ?: ChapterState()

    fun saveState(courseId: String, chapterId: String, state: ChapterState) =
        write(stateFile(courseId, chapterId), ChapterState.serializer(), state)

    /** Deletes the draft of a chapter and its verification. False when there is none. */
    fun deleteChapter(courseId: String, chapterId: String): Boolean {
        val deleted = Files.deleteIfExists(chapterFile(courseId, chapterId).toPath())
        Files.deleteIfExists(stateFile(courseId, chapterId).toPath())
        return deleted
    }

    fun deleteCourse(courseId: String) {
        check(courseDir(courseId).deleteRecursively()) { "Some files of course '$courseId' couldn't be deleted. Try again." }
    }

    private fun checkedId(id: String, what: String): String {
        require(CourseValidator.isValidId(id)) { "Invalid $what id: use lowercase words joined by '-', at most 80 characters" }
        return id
    }

    private fun <T> read(file: File, serializer: KSerializer<T>): T = try {
        FileJson.decodeFromString(serializer, file.readText())
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException("The saved course file ${file.name} is damaged: ${e.message?.take(200)}")
    }

    /** The old file stays whole until the new one is on disk. */
    private fun <T> write(file: File, serializer: KSerializer<T>, value: T) {
        file.parentFile.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(FileJson.encodeToString(serializer, value).toByteArray())
            out.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        const val MAX_CHAPTER_BYTES = 2 * 1024 * 1024

        private val FileJson = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
