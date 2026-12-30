package com.whiteboard2.app.course

import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.exampleRef
import kotlinx.serialization.Serializable

/** What a tap in the course asks for. */
sealed interface CourseAction {
    data class OpenStep(val stepId: String) : CourseAction
    data object StartQuiz : CourseAction
    data class Solve(val problemId: String) : CourseAction
    data class OpenScratch(val problemId: String, val number: Int) : CourseAction
    data class AddPage(val problemId: String) : CourseAction
    data class NewScratch(val problemId: String) : CourseAction
    data class ToggleExample(val stepId: String) : CourseAction

    /** A null [kpId] is the quiz. */
    data class Check(val kpId: String?) : CourseAction
}

/** [action] is an index in [CoursePage.actions], or -1 when the button is disabled. */
@Serializable
data class CourseButton(val label: String, val action: Int, val style: String)

/** One piece of a course page. course.js draws each [type]. */
@Serializable
data class CourseBlock(
    val type: String,
    val text: String = "",
    val math: List<MathSpan> = emptyList(),
    /** good, bad, warn or info. */
    val tone: String = "",
    /** Small text next to or under [text]. */
    val label: String = "",
    val action: Int = -1,
    val buttons: List<CourseButton> = emptyList(),
    val blocks: List<CourseBlock> = emptyList(),
    /** The id of a figure, whose caption is [text]. */
    val figure: String = "",
    /** In CSS pixels. */
    val height: Int = 0,
    /** The figure is interactive. */
    val live: Boolean = false,
)

/** One page of the course: a step, or the contents. It never holds a solution that is still locked. */
data class CoursePage(
    /** The scroll position is kept while this stays the same. */
    val key: String,
    val blocks: List<CourseBlock>,
    val actions: List<CourseAction>,
    /** The figures in [blocks]. No other figure may reach the web page. */
    val figures: List<CourseFigure> = emptyList(),
)

/** The key of the page of a step. */
fun stepPageKey(sectionId: String, stepId: String): String = "$sectionId/step/$stepId"

/** Where the student is in a course note. */
data class CoursePlace(
    /** Blank until the student has opened a step. */
    val stepId: String = "",
    /** The contents show instead of the step. */
    val contents: Boolean = false,
    /** Examples whose solution is open. */
    val shownExamples: Set<String> = emptySet(),
)

/** The step at [place], or null when the contents show. */
fun CourseNote.stepAt(place: CoursePlace): StepRef? =
    if (place.contents) null else steps.firstOrNull { it.step.id == place.stepId }

/**
 * Where the course opens from a canvas page that answers [pageProblemId]: at that problem or example.
 * From any other page it opens where the student was [last]. The first time, that is the contents of a
 * chapter or the first problem of a quiz.
 */
fun placeForPage(note: CourseNote, pageProblemId: String, last: CoursePlace): CoursePlace {
    val ref = note.stepOfPage(pageProblemId)
        ?: note.steps.firstOrNull { it.step.id == last.stepId }
        ?: note.steps.firstOrNull().takeIf { note.isQuiz }
        ?: return last.copy(stepId = "", contents = true)
    return last.copy(stepId = ref.step.id, contents = false)
}

/**
 * Where a swipe goes: one step on (1) or back (-1), across kps. Null at the ends of the chapter. From
 * the contents, a swipe forward goes to the step that is open, or the first.
 */
fun turnPlace(note: CourseNote, place: CoursePlace, direction: Int): CoursePlace? {
    val index = note.steps.indexOfFirst { it.step.id == place.stepId }
    val target = when {
        note.stepAt(place) != null -> index + direction
        direction > 0 -> index.coerceAtLeast(0)
        else -> -1
    }
    return note.steps.getOrNull(target)?.let { place.copy(stepId = it.step.id, contents = false) }
}

/** [stopped] are figures that ended the web process. They are left out. */
fun coursePage(note: CourseNote, place: CoursePlace, stopped: Set<CourseFigure> = emptySet()): CoursePage {
    val builder = CoursePageBuilder(note, place, stopped)
    val ref = note.stepAt(place)
    return when {
        note.chapter == null -> builder.missing()
        ref != null -> builder.step(ref)
        else -> builder.contents()
    }
}

private class CoursePageBuilder(
    private val note: CourseNote,
    private val place: CoursePlace,
    private val stopped: Set<CourseFigure>,
) {
    private val actions = ArrayList<CourseAction>()
    private val blocks = ArrayList<CourseBlock>()
    private val figures = LinkedHashSet<CourseFigure>()

    fun missing(): CoursePage {
        blocks += note("info", "This chapter isn't on this tablet yet. It appears here after the next sync.")
        return page("${note.sectionId}/missing")
    }

    fun contents(): CoursePage {
        val chapter = note.chapter!!
        if (note.isQuiz) {
            blocks += CourseBlock(type = "title", text = "Chapter quiz")
            blocks += markdown("meta", chapter.title)
            blocks += CourseBlock(type = "steps", blocks = note.steps.map(::stepRow))
            return page("${note.sectionId}/contents")
        }
        blocks += markdown("title", chapter.title)
        blocks += removed()
        val passed = chapter.kps.count { note.kpState(it).status == KpStatus.PASSED }
        blocks += CourseBlock(
            type = "meta",
            text = joined(levelLabel(chapter.level), bookLabel(chapter.bookPages), "$passed of ${chapter.kps.size} kps passed"),
        )
        if (chapter.missingSemester) {
            blocks += note("info", "Missing semester: the book needs this, but doesn't teach it.")
        }
        val openKp = note.steps.firstOrNull { it.step.id == place.stepId }?.kpId ?: chapter.kps.firstOrNull()?.id
        chapter.kps.forEachIndexed { index, kp ->
            val state = note.kpState(kp)
            val steps = note.steps.filter { it.kpId == kp.id }
            val suggest = note.suggestedBefore(kp) != null && state.status == KpStatus.NOT_STARTED
            blocks += markdown("kp", kp.title).copy(
                label = statusLabel(state) + if (suggest) " · better after kp $index" else "",
                tone = statusTone(state.status),
                action = steps.firstOrNull()?.let { action(CourseAction.OpenStep(it.step.id)) } ?: -1,
            )
            if (kp.id == openKp) blocks += CourseBlock(type = "steps", blocks = steps.map(::stepRow))
        }
        if (chapter.quizProblems.isNotEmpty()) {
            blocks += CourseBlock(type = "h2", text = "Chapter quiz")
            blocks += CourseBlock(
                type = "text",
                text = "${count(chapter.quizProblems.size, "problem")}, no timer, book closed. " +
                    if (passed < chapter.kps.size) "It works best after all the kps, but you can start now." else "",
            )
            blocks += buttons(button("Start quiz", CourseAction.StartQuiz, if (passed == chapter.kps.size) FILLED else TONAL))
        }
        return page("${note.sectionId}/contents")
    }

    private fun stepRow(ref: StepRef): CourseBlock {
        val result = note.resultOf(ref)
        val (label, tone) = when {
            result?.solved == true -> "Solved" to "good"
            result != null -> "Not solved yet" to "bad"
            ref.scratchId != null && note.hasInk(ref.scratchId) -> "Tried" to "info"
            else -> "" to ""
        }
        return title("step", ref).copy(label = label, tone = tone, action = action(CourseAction.OpenStep(ref.step.id)))
    }

    /** A problem has no title of its own. */
    private fun title(type: String, ref: StepRef): CourseBlock =
        if (ref.step.title.isBlank()) CourseBlock(type = type, text = ref.name) else markdown(type, ref.step.title)

    fun step(ref: StepRef): CoursePage {
        val chapter = note.chapter!!
        val kp = chapter.kps.firstOrNull { it.id == ref.kpId }
        blocks += if (kp == null) {
            CourseBlock(type = "meta", text = "Chapter quiz")
        } else {
            markdown("meta", joined("Kp ${chapter.kps.indexOf(kp) + 1}: ${kp.title}", bookLabel(kp.bookPages)))
        }
        blocks += title("title", ref)
        blocks += removed()
        if (ref.index == 0) blocks += if (kp == null) beforeQuiz() else beforeKp(kp)
        when (ref.step.kind) {
            StepKind.READ -> blocks += prose(ref.step.text)
            StepKind.EXAMPLE -> example(ref)
            StepKind.PROBLEM -> {
                problem(ref)
                blocks += check(kp?.id, if (kp == null) note.quizState() else note.kpState(kp))
            }
        }
        if (kp != null && ref.index == ref.count - 1) endOfKp(kp)
        return page(stepPageKey(note.sectionId, ref.step.id))
    }

    private fun beforeQuiz(): List<CourseBlock> =
        if (note.checks[QUIZ_SCOPE] != null) {
            emptyList()
        } else {
            listOf(note("info", "Keep the book and your notes closed. There is no timer. Solutions open after Claude has checked the quiz."))
        }

    /** Only advice: nothing is locked. */
    private fun beforeKp(kp: CourseKp): List<CourseBlock> {
        val needs = note.missingNeeds(kp)
        if (needs.isNotEmpty()) {
            return listOf(note("warn", "This needs ${needs.joinToString(" and ", transform = ::plainTitle)}, not passed yet. You can still go on."))
        }
        val before = note.suggestedBefore(kp) ?: return emptyList()
        return listOf(note("info", "It helps to try every problem in \"${plainTitle(before.title)}\" first. You can still go on."))
    }

    private fun endOfKp(kp: CourseKp) {
        val chapter = note.chapter!!
        val state = note.kpState(kp)
        val next = chapter.kps.getOrNull(chapter.kps.indexOf(kp) + 1)
        val ready = state.allAttempted || state.status == KpStatus.PASSED
        val button = when {
            next != null -> note.steps.firstOrNull { it.kpId == next.id }?.let {
                val label = (if (ready) "Next: " else "Go on anyway: ") + plainTitle(next.title)
                button(label, CourseAction.OpenStep(it.step.id), if (ready) FILLED else TEXT)
            }
            chapter.quizProblems.isNotEmpty() -> button("Start quiz", CourseAction.StartQuiz, if (ready) FILLED else TONAL)
            else -> null
        }
        blocks += CourseBlock(type = "h2", text = if (next != null) "Next kp" else "End of the chapter")
        if (!ready) {
            blocks += CourseBlock(type = "text", text = "Better to try every problem here first: ${state.total - state.attempted} left.")
        }
        if (button != null) blocks += buttons(button)
    }

    private fun example(ref: StepRef) {
        val id = exampleRef(ref.step.id)
        val tried = note.hasInk(id)
        val shown = tried && ref.step.id in place.shownExamples
        val toggle = button(
            if (shown) "Hide solution" else "Show solution",
            CourseAction.ToggleExample(ref.step.id).takeIf { tried },
            TONAL,
        )
        blocks += CourseBlock(type = "locked", text = ref.name)
        blocks += prose(ref.step.text)
        blocks += scratchButtons(id, solveLabel = "Try it", solveStyle = FILLED, extra = toggle)
        if (!tried) blocks += locked("Try it on a scratch page first. Then you can open the solution.")
        if (shown) {
            blocks += CourseBlock(type = "h2", text = "Solution")
            blocks += prose(ref.step.solution)
        }
    }

    private fun problem(ref: StepRef) {
        val problem = note.chapter!!.problems.first { it.id == ref.step.id }
        val result = note.resultFor(problem)
        blocks += CourseBlock(type = "locked", text = joined(kindLabel(problem.kind), problem.origin))
        blocks += prose(problem.question)
        blocks += scratchButtons(problem.id, solveLabel = "Solve", solveStyle = if (result == null) FILLED else TONAL)
        if (result == null) {
            blocks += locked(
                if (note.hasInk(problem.id)) {
                    "The solution is hidden until Claude has checked this problem."
                } else {
                    "The solution is hidden. Solve this first, then ask Claude to check it."
                },
            )
            return
        }
        blocks += resultBlock(result)
        if (result.feedback.isNotBlank()) blocks += markdown("md", result.feedback)
        blocks += CourseBlock(type = "h2", text = "Solution")
        blocks += prose(problem.solution)
        if (problem.keyPoints.isNotEmpty()) {
            blocks += CourseBlock(type = "h3", text = "Key points")
            blocks += CourseBlock(type = "list", blocks = problem.keyPoints.map { markdown("md", it) })
        }
    }

    private fun resultBlock(result: ProblemResult): CourseBlock = when {
        result.solved && result.slip -> CourseBlock(type = "status", tone = "good", text = "Solved, with a small slip")
        result.solved -> CourseBlock(type = "status", tone = "good", text = "Solved")
        result.slip -> CourseBlock(type = "status", tone = "warn", text = "Not solved: a small slip, the idea is right")
        else -> CourseBlock(type = "status", tone = "bad", text = "Not solved yet")
    }

    private fun scratchButtons(
        problemId: String,
        solveLabel: String,
        solveStyle: String,
        extra: CourseButton? = null,
    ): CourseBlock {
        val scratches = scratchesOf(note.pages, problemId)
        val row = ArrayList<CourseButton>()
        row += button(solveLabel, CourseAction.Solve(problemId), solveStyle)
        if (scratches.isNotEmpty()) {
            row += button("Add page", CourseAction.AddPage(problemId), TEXT)
            row += button("New scratch", CourseAction.NewScratch(problemId), TEXT)
        }
        extra?.let { row += it }
        for (scratch in scratches) {
            val detail = when {
                !scratch.hasInk -> " · empty"
                scratch.pageIndices.size > 1 -> " · ${scratch.pageIndices.size} pages"
                else -> ""
            }
            row += button("Scratch ${scratch.number}$detail", CourseAction.OpenScratch(problemId, scratch.number), CHIP)
        }
        return buttons(*row.toTypedArray())
    }

    /** One check covers the whole kp or quiz, so every problem has this. */
    private fun check(kpId: String?, state: KpState): CourseBlock {
        val check = note.checks[kpId ?: QUIZ_SCOPE]
        val card = ArrayList<CourseBlock>()
        if (check != null) {
            card += summary(check, state)
            if (check.summary.isNotBlank()) card += markdown("md", check.summary)
        }
        val text = when {
            state.attempted == 0 -> "Write something for at least one problem, then ask Claude to check it."
            state.attempted < state.total ->
                "${state.attempted} of ${state.total} tried. If you're stuck, leave what you have: it counts as a try."
            check != null -> "New work? Ask Claude to check again."
            else -> "All ${state.total} tried. Claude reads every scratch, then the solutions open here."
        }
        card += CourseBlock(type = "text", text = text)
        card += buttons(
            button(
                if (check != null) "Check again with Claude" else "Check with Claude",
                CourseAction.Check(kpId).takeIf { state.attempted > 0 },
                if (check != null) TONAL else FILLED,
            ),
        )
        return CourseBlock(type = "card", tone = "accent", blocks = card)
    }

    private fun summary(check: CourseCheck, state: KpState) = CourseBlock(
        type = "status",
        text = (if (check.passed) "Passed" else "Not passed yet") + ": ${state.solved} of ${check.results.size} solved",
    )

    private fun removed(): List<CourseBlock> =
        if (note.isRemoved) listOf(locked("This chapter was removed from the course. Your note stays.")) else emptyList()

    /** Markdown with its figures. Call it only for text that the student may see now. */
    private fun prose(source: String): List<CourseBlock> = splitFigures(source).map { part ->
        when (part) {
            is MarkdownPart.Text -> markdown("md", part.markdown)
            is MarkdownPart.Figure -> figure(note.chapter!!.figures.firstOrNull { it.id == part.id })
        }
    }

    private fun figure(figure: CourseFigure?): CourseBlock {
        if (figure == null) return locked("A figure is missing here.")
        if (figure in stopped) return note("info", "This figure stopped responding.")
        figures += figure
        return markdown("figure", figure.caption)
            .copy(figure = figure.id, height = figure.height.coerceIn(FIGURE_HEIGHTS), live = figure.isLive)
    }

    private fun note(tone: String, text: String) = CourseBlock(type = "note", tone = tone, text = text)

    private fun locked(text: String) = CourseBlock(type = "locked", text = text)

    private fun buttons(vararg buttons: CourseButton) = CourseBlock(type = "buttons", buttons = buttons.toList())

    private fun button(label: String, action: CourseAction?, style: String) =
        CourseButton(label, if (action == null) -1 else action(action), style)

    private fun action(action: CourseAction): Int {
        actions += action
        return actions.lastIndex
    }

    private fun page(key: String) = CoursePage(key, blocks, actions, figures.toList())

    private companion object {
        /** A height outside this would make a page hard to read. */
        val FIGURE_HEIGHTS = 80..900

        const val FILLED = "filled"
        const val TONAL = "tonal"
        const val TEXT = "text"
        const val CHIP = "chip"
    }
}

private fun markdown(type: String, source: String): CourseBlock =
    protectMath(source).let { CourseBlock(type = type, text = it.text, math = it.math) }

fun statusLabel(state: KpState): String = when (state.status) {
    KpStatus.NOT_STARTED -> "Not started"
    KpStatus.ATTEMPTED -> "Attempted ${state.attempted} of ${state.total}"
    KpStatus.PASSED -> "Passed"
    KpStatus.NOT_PASSED -> "Not passed yet"
}

private fun statusTone(status: KpStatus): String = when (status) {
    KpStatus.NOT_STARTED -> ""
    KpStatus.ATTEMPTED -> "info"
    KpStatus.PASSED -> "good"
    KpStatus.NOT_PASSED -> "bad"
}

private fun kindLabel(kind: ProblemKind): String = when (kind) {
    ProblemKind.DO -> "Calculate"
    ProblemKind.WHY -> "Explain"
    ProblemKind.BREAK -> "Remove a condition"
    ProblemKind.CONNECT -> "Connect ideas"
    ProblemKind.PROVE -> "Prove"
}

private fun levelLabel(level: CourseLevel): String = when (level) {
    CourseLevel.UNDERGRAD -> "Undergraduate"
    CourseLevel.GRADUATE -> "Graduate"
    CourseLevel.PHD -> "PhD"
}

private fun bookLabel(pages: String): String = when {
    pages.isBlank() -> ""
    pages.first().isDigit() -> "Book p. $pages"
    else -> pages
}

private fun count(n: Int, noun: String) = if (n == 1) "1 $noun" else "$n ${noun}s"

private fun joined(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString(" · ")
