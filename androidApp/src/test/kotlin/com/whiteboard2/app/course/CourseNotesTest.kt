package com.whiteboard2.app.course

import com.whiteboard2.app.ui.course.CoursePanelState
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.ProblemUse
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.chapterSourceId
import com.whiteboard2.course.checkSourceId
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CourseNotesTest {

    private fun problem(id: String, kp: String, use: ProblemUse = ProblemUse.KP) = CourseProblem(
        id, kp, ProblemKind.DO, use, question = "Question $id", solution = "SECRET $id", keyPoints = listOf("SECRET point $id"),
    )

    private fun kp(id: String, vararg needs: String, problem: String? = null) = CourseKp(
        id, "Title $id", needs.toList(), bookPages = "4-5",
        steps = listOfNotNull(
            CourseStep("$id-read", StepKind.READ, "Read $id", "Text $id"),
            CourseStep("$id-example", StepKind.EXAMPLE, "Example title $id", "Example $id", "SECRET example $id"),
            problem?.let { CourseStep(it, StepKind.PROBLEM) },
            CourseStep("$id-read-2", StepKind.READ, "More $id", "More text $id"),
        ),
    )

    private val chapter = CourseChapter(
        courseId = "sde",
        id = "ito",
        title = "Itô calculus",
        level = CourseLevel.GRADUATE,
        kps = listOf(kp("one", problem = "one-b"), kp("two", "one", "measure")),
        problems = listOf(
            problem("one-a", "one"), problem("one-b", "one"), problem("two-a", "two"),
            problem("one-r", "one", ProblemUse.REVIEW), problem("quiz-a", "one", ProblemUse.QUIZ),
        ),
    )
    private val ref = chapterSourceId("sde", "ito")

    private fun page(index: Int, problem: String = "", scratch: Int = 0, ink: Boolean = true) =
        ScratchPage(index, ScratchTag(problem, scratch), ink)

    private fun check(scope: String, vararg solved: Pair<String, Boolean>) =
        CourseCheck("sec", ref, scope, solved.map { (id, ok) -> ProblemResult(id, ok) }, checkedAt = 1)

    private fun note(vararg pages: ScratchPage, tag: String = NoteTag.CHAPTER) =
        CourseNote("sec", "Itô calculus", tag, chapter, pages.toList(), kpTitles = mapOf("one" to "Title one", "measure" to "Measures"))

    private fun page(note: CourseNote, stepId: String, vararg shownExamples: String) =
        coursePage(note, CoursePlace(stepId, shownExamples = shownExamples.toSet()))

    private fun textOf(page: CoursePage): String = page.blocks.toString()

    @Test
    fun kpGoesFromNotStartedToAttemptedToPassed() {
        val one = chapter.kps[0]
        assertEquals(KpState(KpStatus.NOT_STARTED, 0, 2, 0), note(page(0)).kpState(one))
        assertEquals("an empty scratch is not an attempt", 0, note(page(0, "one-a", 1, ink = false)).kpState(one).attempted)

        val tried = note(page(0), page(1, "one-a", 1), page(2, "one-a", 2))
        assertEquals(KpState(KpStatus.ATTEMPTED, 1, 2, 0), tried.kpState(one))

        val half = tried.copy(checks = mapOf("one" to check("one", "one-a" to true, "one-b" to false)))
        assertEquals(KpStatus.PASSED, half.kpState(one).status)
        val none = tried.copy(checks = mapOf("one" to check("one", "one-a" to false, "one-b" to false)))
        assertEquals(KpStatus.NOT_PASSED, none.kpState(one).status)
    }

    @Test
    fun nextKpIsSuggestedAfterEveryProblemWasTried() {
        val (one, two) = chapter.kps
        assertNull(note().suggestedBefore(one))
        assertEquals(one, note(page(0, "one-a", 1)).suggestedBefore(two))
        assertNull(note(page(0, "one-a", 1), page(1, "one-b", 1)).suggestedBefore(two))
        assertNull(note().copy(passedKps = setOf("one")).suggestedBefore(two))
    }

    @Test
    fun missingNeedsAreNamedButNeverBlock() {
        val two = chapter.kps[1]
        assertEquals(listOf("Title one", "Measures"), note().missingNeeds(two))
        assertEquals(listOf("Measures"), note().copy(passedKps = setOf("one")).missingNeeds(two))
        assertTrue(CourseAction.OpenStep("two-read") in coursePage(note(), CoursePlace(contents = true)).actions)
        assertTrue("one-a" in note().steps.filter { it.kpId == "one" }.last().step.id)
        assertTrue(CourseAction.OpenStep("two-read") in page(note(), "one-a").actions)
        assertTrue("This needs Title one and Measures" in textOf(page(note(), "two-read")))
        assertFalse("only before the first step", "This needs" in textOf(page(note(), "two-example")))
    }

    @Test
    fun solutionsStayOutOfEveryPageUntilTheProblemIsChecked() {
        val tried = note(page(0, "one-a", 1), page(1, "one-b", 1))
        val everyPage = tried.steps.map { page(tried, it.step.id, "one-example", "two-example") } +
            coursePage(tried, CoursePlace(contents = true))
        for (page in everyPage) assertFalse(page.key, "SECRET" in textOf(page))

        val checked = tried.copy(checks = mapOf("one" to check("one", "one-a" to false)))
        assertTrue("SECRET one-a" in textOf(page(checked, "one-a")) && "SECRET point one-a" in textOf(page(checked, "one-a")))
        assertFalse("SECRET" in textOf(page(checked, "one-b")))
    }

    @Test
    fun exampleSolutionOpensOnlyAfterATry() {
        val toggle = CourseAction.ToggleExample("one-example")
        val empty = note(page(0, "example:one-example", 1, ink = false))
        assertFalse(toggle in page(empty, "one-example", "one-example").actions)
        val tried = note(page(0, "example:one-example", 1))
        assertTrue("SECRET example one" in textOf(page(tried, "one-example", "one-example")))
        assertFalse("SECRET" in textOf(page(tried, "one-example")))
        assertTrue(toggle in page(tried, "one-example").actions)
    }

    @Test
    fun quizHasOnlyItsQuestionsBeforeTheCheck() {
        val quiz = note(page(0, "quiz-a", 1), tag = NoteTag.QUIZ)
        assertEquals(listOf("quiz-a"), quiz.steps.map { it.step.id })
        val before = textOf(page(quiz, "quiz-a"))
        assertTrue("Question quiz-a" in before)
        for (hidden in listOf("SECRET", "Text one", "Example one", "Question one-a")) assertFalse(hidden, hidden in before)
        // A kp check with the same problem must not open the quiz.
        assertFalse("SECRET" in textOf(page(quiz.copy(checks = mapOf("one" to check("one", "quiz-a" to true))), "quiz-a")))
        val after = quiz.copy(checks = mapOf(QUIZ_SCOPE to check(QUIZ_SCOPE, "quiz-a" to true)))
        assertTrue("SECRET quiz-a" in textOf(page(after, "quiz-a")))
    }

    @Test
    fun checkNeedsInkAndSaysWhatToCheck() {
        assertFalse(page(note(), "one-a").actions.any { it is CourseAction.Check })
        val tried = note(page(0, "one-a", 1))
        assertTrue("from any problem of the kp", CourseAction.Check("one") in page(tried, "one-b").actions)
        assertEquals(
            "Check my work in Whiteboard2: note \"Itô calculus\" (section sec), kp one. Use course_get_work, then course_save_check.",
            checkPrompt(tried, "one"),
        )
        assertFalse("\n" in checkPrompt(tried.copy(name = "a\"\nb"), null))
    }

    @Test
    fun scratchesAreNumberedPerProblem() {
        val pages = listOf(page(0), page(1, "a", 1), page(2, "b", 1), page(3, "a", 1, ink = false), page(4, "a", 3, ink = false))
        assertEquals(
            listOf(Scratch(1, listOf(1, 3), hasInk = true), Scratch(3, listOf(4), hasInk = false)),
            scratchesOf(pages, "a"),
        )
        assertEquals(4, nextScratchNumber(pages, "a"))
        assertEquals(1, nextScratchNumber(pages, "new"))
        assertEquals("ordinary pages are nobody's scratch", emptyList<Scratch>(), scratchesOf(pages, ""))
        assertEquals("the visible scratch goes on", 1, scratchToContinue(pages, "a", ScratchTag("a", 1)))
        assertEquals("else the latest", 3, scratchToContinue(pages, "a", ScratchTag("b", 1)))
    }

    @Test
    fun pagesSayWhatTheyAnswer() {
        // The kp places one-b before one-a, so one-b is Problem 1.
        val note = note(page(0), page(1, "one-a", 1), page(2, "example:one-example", 1), page(3, "one-a", 1), page(4, "gone", 1))
        assertNull(note.pageLabel(0))
        assertNull(note.pageLabel(9))
        assertEquals("Problem 2 · scratch 1 · page 1 of 2", note.pageLabel(1))
        assertEquals("Worked example · scratch 1", note.pageLabel(2))
        assertEquals("Old problem · scratch 1", note.pageLabel(4))
    }

    @Test
    fun severalExamplesAreNumbered() {
        val second = CourseStep("one-example-2", StepKind.EXAMPLE, "Again", "q", "s")
        val first = chapter.kps[0]
        val note = note(page(0, "example:one-example-2", 1))
            .copy(chapter = chapter.copy(kps = listOf(first.copy(steps = first.steps + second))))
        assertEquals("Worked example 2 · scratch 1", note.pageLabel(0))
    }

    @Test
    fun aRemovedChapterStaysReadableInItsNote() {
        val section = SectionMeta("sec", "nb", "Itô", 1, 1, tag = NoteTag.CHAPTER, courseRef = ref)
        val notebook = Notebook("nb", "Book", "#000", 1, listOf(section))
        val pages = listOf(page(0, "one-a", 1))
        val read = { sha: String -> chapter.takeIf { sha == "old" } }
        val note = courseNote(notebook, section, pages, read, { null }, removedChapter = { "old" })
        assertTrue(note.isRemoved)
        assertEquals(pages, note.pages)
        assertTrue("This chapter was removed" in textOf(page(note, "one-a")) && "Question one-a" in textOf(page(note, "one-a")))
        assertFalse("SECRET" in textOf(page(note, "one-a")))

        val back = notebook.copy(sources = listOf(Source("old", "x", KIND_COURSE_CHAPTER, externalSourceId = ref)))
        assertFalse(courseNote(back, section, pages, read, { null }, removedChapter = { "old" }).isRemoved)
        assertNull(courseNote(notebook, section, pages, read, { null }).chapter)
    }

    @Test
    fun courseNotesHaveAStableIdPerNotebookAndTag() {
        val id = courseSectionId("nb", ref, NoteTag.CHAPTER)
        assertEquals(id, courseSectionId("nb", ref, NoteTag.CHAPTER))
        assertNotEquals(id, courseSectionId("nb", ref, NoteTag.QUIZ))
        assertNotEquals(id, courseSectionId("other", ref, NoteTag.CHAPTER))
        assertFalse('/' in id)
    }

    @Test
    fun aNoteGetsItsOwnChecksAndTheWholeCoursesPassedKps() {
        val section = SectionMeta("sec", "nb", "Itô", tag = NoteTag.CHAPTER, courseRef = ref)
        val checks = mapOf(
            "c1" to check("one", "one-a" to true),
            "c2" to check("measure", "m" to true).copy(sectionId = "sec-2", chapterSourceId = chapterSourceId("sde", "measure")),
            "c3" to check("other", "o" to true).copy(sectionId = "sec-3", chapterSourceId = chapterSourceId("algebra", "x")),
        )
        val notebook = Notebook(
            id = "nb",
            name = "SDE",
            sources = listOf(Source("ch", "ito.json", KIND_COURSE_CHAPTER, externalSourceId = ref)) +
                checks.map { (sha, c) -> Source(sha, sha, KIND_COURSE_CHECK, externalSourceId = checkSourceId(c.sectionId, c.scopeId)) },
        )
        val note = courseNote(notebook, section, emptyList(), { chapter.takeIf { _ -> it == "ch" } }, checks::get)
        assertEquals(chapter, note.chapter)
        assertEquals(setOf("one"), note.checks.keys)
        assertEquals(setOf("one", "measure"), note.passedKps)
        assertNull(notebook.activeSource)
    }

    @Test
    fun chaptersAreListedInCourseOrderAndUnreadableOnesAreLeftOut() {
        val chapters = mapOf("b" to chapter.copy(id = "b", title = "B", order = 0), "a" to chapter.copy(id = "a", title = "\$\\sigma\$-algebras", order = 1))
        val notebook = Notebook(
            "nb", "SDE",
            sources = listOf("a", "bad", "b").map { Source(it, it, KIND_COURSE_CHAPTER, externalSourceId = "course/sde/$it") },
        )
        assertEquals(listOf("B", "sigma-algebras"), libraryChapters(notebook, chapters::get).map { it.title })
    }

    private val order = listOf(
        "one-read", "one-example", "one-b", "one-read-2", "one-a",
        "two-read", "two-example", "two-read-2", "two-a",
    )

    @Test
    fun swipesGoThroughEveryStepOfTheChapterAndBack() {
        val note = note()
        assertEquals("problems that no step places come last", order, note.steps.map { it.step.id })
        assertEquals("a position counts within the kp", 4 to 5, note.stepOfPage("one-a")!!.let { it.index to it.count })

        val on = generateSequence(CoursePlace("one-read")) { turnPlace(note, it, 1) }.map { it.stepId }.toList()
        assertEquals(order, on)
        val back = generateSequence(CoursePlace("two-a")) { turnPlace(note, it, -1) }.map { it.stepId }.toList()
        assertEquals("back from a kp goes to the end of the one before", order.reversed(), back)
    }

    @Test
    fun fromTheContentsASwipeGoesToTheOpenStep() {
        assertEquals(CoursePlace("one-read"), turnPlace(note(), CoursePlace(contents = true), 1))
        assertEquals(CoursePlace("two-read"), turnPlace(note(), CoursePlace("two-read", contents = true), 1))
        assertNull(turnPlace(note(), CoursePlace("two-read", contents = true), -1))
        assertNull(turnPlace(note().copy(chapter = null), CoursePlace(), 1))
    }

    @Test
    fun theCourseOpensAtTheStepOfTheVisiblePage() {
        val last = CoursePlace("two-a", contents = true, shownExamples = setOf("two-example"))
        assertEquals(CoursePlace("one-b", shownExamples = setOf("two-example")), placeForPage(note(), "one-b", last))
        assertEquals(CoursePlace("one-example"), placeForPage(note(), "example:one-example", CoursePlace()))
    }

    @Test
    fun fromAnOrdinaryPageTheCourseOpensWhereTheStudentWas() {
        assertEquals("the contents the first time", CoursePlace(contents = true), placeForPage(note(), "", CoursePlace()))
        assertEquals(CoursePlace("two-a"), placeForPage(note(), "", CoursePlace("two-a", contents = true)))
        assertEquals("a problem that is gone", CoursePlace("two-a"), placeForPage(note(), "gone", CoursePlace("two-a")))
        assertEquals("a step that is gone", CoursePlace(contents = true), placeForPage(note(), "", CoursePlace("gone")))
    }

    @Test
    fun aQuizOpensAtItsOwnProblem() {
        val quiz = note(tag = NoteTag.QUIZ)
        assertEquals(CoursePlace("quiz-a"), placeForPage(quiz, "quiz-a", CoursePlace()))
        assertEquals("the first time", CoursePlace("quiz-a"), placeForPage(quiz, "", CoursePlace()))
        assertEquals("missing", coursePage(quiz.copy(chapter = null), CoursePlace("quiz-a")).key.substringAfter('/'))
    }

    @Test
    fun closingTheContentsGoesBackToTheStep() {
        val state = CoursePanelState()
        state.openAt(note(), "")
        assertFalse("no step yet, so the course closes", state.closeContents(note()))
        state.openStep("sec", "one-b")
        state.openContents("sec")
        assertTrue(state.closeContents(note()))
        assertEquals("one-b", note().stepAt(state.place("sec"))?.step?.id)
        assertTrue(state.turn(note(), 1))
        assertEquals("one-read-2", state.place("sec").stepId)
    }

    @Test
    fun theChoiceBetweenFullScreenAndBesideThePageIsKept() {
        val state = CoursePanelState()
        state.openAt(note(), "one-a")
        assertTrue("full screen first", state.expanded)
        state.showCanvas()
        assertFalse(state.open)

        state.openAt(note(), "one-a")
        state.toggleExpanded()
        state.close()
        state.swipeUp(note(), "one-a")
        assertTrue(state.open && !state.expanded)
        state.swipeUp(note(), "one-a")
        assertTrue("a swipe makes the panel full screen", state.expanded)
        state.showCanvas()
        assertTrue("and writing puts it back beside the page", state.open && !state.expanded)
    }

    @Test
    fun onlyANoteChosenInTheAppOpensItsCourse() {
        val state = CoursePanelState()
        state.onNoteShown("first")
        assertNull(state.noteToOpen)
        state.onNoteShown("sec")
        assertEquals("sec", state.noteToOpen)
        state.openAt(note(), "")
        state.onNoteShown("sec")
        assertTrue(state.open)
        state.onNoteShown("first")
        assertFalse(state.open)
    }
}
