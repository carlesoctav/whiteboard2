package com.whiteboard2.app.course

import com.whiteboard2.app.data.sha256Hex
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.exampleRef
import com.whiteboard2.model.NoteTag

fun isCourseKind(kind: String): Boolean = kind == KIND_COURSE_CHAPTER || kind == KIND_COURSE_CHECK

/** The problem and attempt a page belongs to. Blank for an ordinary page. */
data class ScratchTag(val problemId: String = "", val scratch: Int = 0) {
    val isScratch: Boolean get() = problemId.isNotBlank()
}

/** One page of a note, as the course needs it. */
data class ScratchPage(val pageIndex: Int, val tag: ScratchTag, val hasInk: Boolean)

/** One attempt at a problem, on one or more pages. */
data class Scratch(val number: Int, val pageIndices: List<Int>, val hasInk: Boolean)

/** One page of the course: a step of a kp, or a problem of the quiz. */
data class StepRef(
    /** Blank in the quiz. */
    val kpId: String,
    val step: CourseStep,
    /** Position in the kp or quiz, which has [count] steps. */
    val index: Int,
    val count: Int,
    /** Such as "Problem 2". Counts only the same kind of step. */
    val name: String,
) {
    /** The `problem_id` of its scratch pages, or null when there is nothing to solve. */
    val scratchId: String? = when (step.kind) {
        StepKind.READ -> null
        StepKind.EXAMPLE -> exampleRef(step.id)
        StepKind.PROBLEM -> step.id
    }
}

private fun stepRefs(kpId: String, steps: List<CourseStep>): List<StepRef> = steps.mapIndexed { index, step ->
    val same = steps.filter { it.kind == step.kind }
    val number = same.indexOf(step) + 1
    val name = when (step.kind) {
        StepKind.READ -> "Page $number"
        StepKind.EXAMPLE -> if (same.size > 1) "Worked example $number" else "Worked example"
        StepKind.PROBLEM -> "Problem $number"
    }
    StepRef(kpId, step, index, steps.size, name)
}

/**
 * The id of the note for a chapter or its quiz. It has no '/', because check results put it in a
 * path, and it depends on the notebook, because section ids are unique across notebooks.
 */
fun courseSectionId(notebookId: String, courseRef: String, tag: String): String =
    "sec-$tag-" + sha256Hex("$notebookId\n$courseRef".toByteArray()).take(20)

fun scratchesOf(pages: List<ScratchPage>, problemId: String): List<Scratch> =
    pages.filter { it.tag.isScratch && it.tag.problemId == problemId }
        .groupBy { it.tag.scratch }
        .toSortedMap()
        .map { (number, own) -> Scratch(number, own.map { it.pageIndex }, own.any { it.hasInk }) }

fun nextScratchNumber(pages: List<ScratchPage>, problemId: String): Int =
    (scratchesOf(pages, problemId).maxOfOrNull { it.number } ?: 0) + 1

/** The scratch that "Add page" continues: the one on the canvas if it is for this problem, else the latest. */
fun scratchToContinue(pages: List<ScratchPage>, problemId: String, visible: ScratchTag): Int =
    if (visible.problemId == problemId) visible.scratch else (nextScratchNumber(pages, problemId) - 1).coerceAtLeast(1)

enum class KpStatus { NOT_STARTED, ATTEMPTED, PASSED, NOT_PASSED }

data class KpState(val status: KpStatus, val attempted: Int, val total: Int, val solved: Int) {
    val allAttempted: Boolean get() = attempted == total
}

/** A course note that is open: its chapter, its pages and what Claude said about them. */
data class CourseNote(
    val sectionId: String,
    val name: String,
    val tag: String,
    /** Null while the chapter isn't on this tablet. */
    val chapter: CourseChapter?,
    val pages: List<ScratchPage> = emptyList(),
    /** Results for this note, by scope: a kp id or [QUIZ_SCOPE]. */
    val checks: Map<String, CourseCheck> = emptyMap(),
    /** Passed kps anywhere in the course, with this note included. */
    val passedKps: Set<String> = emptySet(),
    /** Titles of all kps in the course, for prerequisites in other chapters. */
    val kpTitles: Map<String, String> = emptyMap(),
    /** The chapter was taken out of the course. [chapter] is the last version that was here. */
    val isRemoved: Boolean = false,
) {
    val isQuiz: Boolean get() = tag == NoteTag.QUIZ

    fun hasInk(problemId: String): Boolean = pages.any { it.hasInk && it.tag.problemId == problemId }

    fun kpState(kp: CourseKp): KpState {
        val problems = chapter?.kpProblems(kp.id).orEmpty()
        return stateOf(problems, checks[kp.id])
    }

    fun quizState(): KpState = stateOf(chapter?.quizProblems.orEmpty(), checks[QUIZ_SCOPE])

    private fun stateOf(problems: List<CourseProblem>, check: CourseCheck?): KpState {
        val attempted = problems.count { hasInk(it.id) }
        val status = when {
            check != null && check.passed -> KpStatus.PASSED
            check != null -> KpStatus.NOT_PASSED
            attempted > 0 -> KpStatus.ATTEMPTED
            else -> KpStatus.NOT_STARTED
        }
        return KpState(status, attempted, problems.size, check?.results?.count { it.solved } ?: 0)
    }

    /** Null until Claude has checked this problem. The solution stays hidden while it is null. */
    fun resultFor(problem: CourseProblem): ProblemResult? =
        checks[if (isQuiz) QUIZ_SCOPE else problem.kpId]?.results?.firstOrNull { it.problemId == problem.id }

    /** The earlier kp whose problems aren't all tried yet. Only a suggestion: any kp can be opened. */
    fun suggestedBefore(kp: CourseKp): CourseKp? {
        val kps = chapter?.kps.orEmpty()
        val previous = kps.getOrNull(kps.indexOfFirst { it.id == kp.id } - 1) ?: return null
        return previous.takeUnless { it.id in passedKps || kpState(it).allAttempted }
    }

    /** Titles of what [kp] needs that hasn't been passed. */
    fun missingNeeds(kp: CourseKp): List<String> =
        kp.needs.filter { it !in passedKps }.map { kpTitles[it] ?: it }

    /** All pages of the course in reading order. */
    val steps: List<StepRef> by lazy {
        when {
            chapter == null -> emptyList()
            isQuiz -> stepRefs("", chapter.quizProblems.map { CourseStep(it.id, StepKind.PROBLEM) })
            else -> chapter.kps.flatMap { stepRefs(it.id, chapter.kpSteps(it.id).filter(::canShow)) }
        }
    }

    /** False for a problem step whose problem is missing. */
    private fun canShow(step: CourseStep) = step.kind != StepKind.PROBLEM || chapter!!.problems.any { it.id == step.id }

    /** The step that a page of the canvas answers, or null for an ordinary page. */
    fun stepOfPage(problemId: String): StepRef? = steps.firstOrNull { it.scratchId == problemId }

    fun resultOf(ref: StepRef): ProblemResult? =
        if (ref.step.kind == StepKind.PROBLEM) resultFor(chapter!!.problems.first { it.id == ref.step.id }) else null

    /** Such as "Problem 2 · scratch 1", or null for an ordinary page. */
    fun pageLabel(pageIndex: Int): String? {
        val tag = pages.getOrNull(pageIndex)?.tag?.takeIf { it.isScratch } ?: return null
        val name = stepOfPage(tag.problemId)?.name ?: "Old problem"
        val own = scratchesOf(pages, tag.problemId).first { it.number == tag.scratch }.pageIndices
        val page = if (own.size > 1) " · page ${own.indexOf(pageIndex) + 1} of ${own.size}" else ""
        return "$name · scratch ${tag.scratch}$page"
    }
}

/** What the student gives Claude to check a kp, or the whole quiz. */
fun checkPrompt(note: CourseNote, kpId: String?): String {
    val name = note.name.replace(Regex("[\"\\r\\n]+"), " ").trim()
    val scope = if (kpId == null) "the quiz" else "kp $kpId"
    return "Check my work in Whiteboard2: note \"$name\" (section ${note.sectionId}), $scope. " +
        "Use course_get_work, then course_save_check."
}

/** Titles may hold math. Outside the web view they are shown as plain text. */
fun plainTitle(markdown: String): String =
    markdown.replace(Regex("\\\\([a-zA-Z]+)"), "$1").replace(Regex("[\\\\$`{}*]"), "").trim()
