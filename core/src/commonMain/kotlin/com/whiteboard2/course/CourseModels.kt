package com.whiteboard2.course

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A course teaches one book. Course -> chapter -> kp -> problems.
 *
 * A published chapter travels to the tablet as one JSON blob, attached to the notebook as a source of kind
 * [KIND_COURSE_CHAPTER]. Check results travel the same way with kind [KIND_COURSE_CHECK]. Both are identified by
 * `external_source_id`: attaching a new blob with the same id replaces the old one. All text fields are Markdown
 * with KaTeX math in `$...$` and `$$...$$`.
 */
const val KIND_PDF = "pdf"
const val KIND_COURSE_CHAPTER = "course_chapter"
const val KIND_COURSE_CHECK = "course_check"
const val COURSE_CONTENT_TYPE = "application/json"

fun chapterSourceId(courseId: String, chapterId: String): String = "course/$courseId/$chapterId"

/** [scopeId] is a kp id, or [QUIZ_SCOPE] for a quiz note. */
fun checkSourceId(sectionId: String, scopeId: String): String = "check/$sectionId/$scopeId"

const val QUIZ_SCOPE = "quiz"

/** The `problem_id` of scratch pages that answer the worked example [stepId]. */
fun exampleRef(stepId: String): String = "example:$stepId"

/** The verification item of a figure. */
fun figureRef(figureId: String): String = "figure:$figureId"

val CourseJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
enum class CourseLevel {
    @SerialName("undergrad") UNDERGRAD,
    @SerialName("graduate") GRADUATE,
    @SerialName("phd") PHD,
}

@Serializable
enum class ProblemKind {
    /** Calculate. */
    @SerialName("do") DO,

    /** Explain. */
    @SerialName("why") WHY,

    /** Remove a condition and see what fails. */
    @SerialName("break") BREAK,

    /** Link to another idea. */
    @SerialName("connect") CONNECT,

    /** Write a proof. */
    @SerialName("prove") PROVE,
    ;

    val isUnderstanding: Boolean get() = this != DO
}

@Serializable
enum class ProblemUse {
    /** Shown in the kp. */
    @SerialName("kp") KP,

    /** Kept unseen for spaced repetition. */
    @SerialName("review") REVIEW,

    /** Shown only in the chapter quiz. */
    @SerialName("quiz") QUIZ,
}

@Serializable
enum class Difficulty {
    @SerialName("easy") EASY,
    @SerialName("medium") MEDIUM,
    @SerialName("hard") HARD,
}

@Serializable
data class CourseProblem(
    val id: String,
    /** The kp this problem tests. */
    @SerialName("kp_id") val kpId: String,
    val kind: ProblemKind,
    val use: ProblemUse = ProblemUse.KP,
    val difficulty: Difficulty = Difficulty.MEDIUM,
    val question: String,
    /** Hidden on the tablet until Claude has checked the problem. */
    val solution: String,
    /** What a correct answer must contain. Used by the checker, hidden like the solution. */
    @SerialName("key_points") val keyPoints: List<String> = emptyList(),
    /** Where it came from, such as "Exercise 4.2, p. 61". Blank when the author made it. */
    val origin: String = "",
)

@Serializable
enum class StepKind {
    /** Something to read. */
    @SerialName("read") READ,

    /** A worked example. The student tries it before the solution can be opened. */
    @SerialName("example") EXAMPLE,

    /** Puts one of the kp's problems at this place. */
    @SerialName("problem") PROBLEM,
}

/** One page of a kp. The student swipes left and right between steps. */
@Serializable
data class CourseStep(
    /** Like a file name: "matrix-decomp-1". For a [StepKind.PROBLEM] step, the id of the problem. */
    val id: String,
    val kind: StepKind,
    val title: String = "",
    /** What to read, or the question of the example. Blank for a problem step. */
    val text: String = "",
    /** Only for an example. Hidden until the student has tried it. */
    val solution: String = "",
)

@Serializable
data class CourseKp(
    val id: String,
    val title: String,
    /** Ids of kps that must be known first, in any chapter of the course. */
    val needs: List<String> = emptyList(),
    @SerialName("book_pages") val bookPages: String = "",
    val steps: List<CourseStep> = emptyList(),
) {
    val examples: List<CourseStep> get() = steps.filter { it.kind == StepKind.EXAMPLE }
}

@Serializable
data class CourseChapter(
    @SerialName("course_id") val courseId: String,
    val id: String,
    val title: String,
    /** Position in the course, from 0. */
    val order: Int = 0,
    val level: CourseLevel,
    /** True when it teaches something the book assumes but doesn't cover. */
    @SerialName("missing_semester") val missingSemester: Boolean = false,
    @SerialName("book_pages") val bookPages: String = "",
    val kps: List<CourseKp> = emptyList(),
    val problems: List<CourseProblem> = emptyList(),
    val figures: List<CourseFigure> = emptyList(),
) {
    /** The figures that the pages, examples and shown problems of a kp use. */
    fun kpFigureIds(kpId: String): Set<String> {
        val steps = kps.firstOrNull { it.id == kpId }?.steps.orEmpty().flatMap { listOf(it.text, it.solution) }
        val problems = kpProblems(kpId).flatMap { listOf(it.question, it.solution) }
        return (steps + problems).flatMap(::figureIdsIn).toSet()
    }

    fun kpProblems(kpId: String): List<CourseProblem> =
        problems.filter { it.kpId == kpId && it.use == ProblemUse.KP }

    /** The steps of a kp in reading order. Problems that no step places come last. */
    fun kpSteps(kpId: String): List<CourseStep> {
        val steps = kps.firstOrNull { it.id == kpId }?.steps.orEmpty()
        val placed = steps.filter { it.kind == StepKind.PROBLEM }.map { it.id }.toSet()
        return steps + kpProblems(kpId).filter { it.id !in placed }.map { CourseStep(it.id, StepKind.PROBLEM) }
    }

    val quizProblems: List<CourseProblem> get() = problems.filter { it.use == ProblemUse.QUIZ }

    fun toJson(): String = CourseJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(raw: String): CourseChapter = CourseJson.decodeFromString(serializer(), raw)
    }
}

@Serializable
data class CourseMeta(
    val id: String,
    val title: String,
    /** What the student wants, such as "Learn this book". */
    val goal: String = "",
    val level: CourseLevel,
    @SerialName("notebook_id") val notebookId: String,
    /** The book PDF, already attached to the notebook. Blank when there is none. */
    @SerialName("book_sha256") val bookSha256: String = "",
)

@Serializable
data class ProblemResult(
    @SerialName("problem_id") val problemId: String,
    val solved: Boolean,
    /** Wrong only through a small slip: the idea was right. */
    val slip: Boolean = false,
    /** Markdown. Says what is right and points at the first wrong step. */
    val feedback: String = "",
)

/** One check of one kp or one quiz. Checking again replaces it. */
@Serializable
data class CourseCheck(
    @SerialName("section_id") val sectionId: String,
    @SerialName("chapter_source_id") val chapterSourceId: String,
    /** A kp id, or [QUIZ_SCOPE]. */
    @SerialName("scope_id") val scopeId: String,
    val results: List<ProblemResult>,
    val summary: String = "",
    @SerialName("checked_at") val checkedAt: Long,
) {
    /** At least half of the problems solved. */
    val passed: Boolean get() = results.isNotEmpty() && results.count { it.solved } * 2 >= results.size

    fun toJson(): String = CourseJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(raw: String): CourseCheck = CourseJson.decodeFromString(serializer(), raw)
    }
}
