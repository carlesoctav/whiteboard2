package com.whiteboard2.app.course

import com.whiteboard2.app.ui.course.CoursePanelState
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.FigurePage
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.chapterSourceId
import com.whiteboard2.model.NoteTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CourseFiguresTest {
    private fun drawn(id: String) = CourseFigure(id, FigureKind.DRAWN, "Caption \$$id\$", 300, "<svg>$id</svg>")
    private fun live(id: String) = CourseFigure(id, FigureKind.INTERACTIVE, "Move $id", 300, "<script>/*$id*/</script>")

    private val chapter = CourseChapter(
        courseId = "sde", id = "ito", title = "Itô", level = CourseLevel.GRADUATE,
        kps = listOf(
            CourseKp(
                "one", "One", emptyList(),
                steps = listOf(
                    CourseStep("read", StepKind.READ, "Read", "Before\n\n![[path]]\n\nAfter\n\n![[nope]]\n\n![[slider]]"),
                    CourseStep("example", StepKind.EXAMPLE, "Example", "Question", "Answer\n\n![[example-answer]]"),
                ),
            ),
        ),
        problems = listOf(
            CourseProblem("p", "one", ProblemKind.DO, question = "Q\n\n![[path]]", solution = "S\n\n![[answer]]", keyPoints = listOf("![[path]]")),
        ),
        figures = listOf(drawn("path"), live("slider"), drawn("example-answer"), drawn("answer")),
    )
    private val note = CourseNote("sec", "Itô", NoteTag.CHAPTER, chapter, listOf(ScratchPage(0, ScratchTag("example:example", 1), true)))

    private fun page(stepId: String, note: CourseNote = this.note, place: CoursePlace = CoursePlace(stepId), stopped: Set<CourseFigure> = emptySet()) =
        coursePage(note, place, stopped)

    private val CoursePage.figureIds get() = figures.map { it.id }

    @Test
    fun aMarkOnItsOwnLineCutsTheText() {
        assertEquals(
            listOf(MarkdownPart.Text("a\n"), MarkdownPart.Figure("one"), MarkdownPart.Figure("two"), MarkdownPart.Text("\nb")),
            splitFigures("a\r\n  ![[one]]\t\r\n![[two]]\r\nb"),
        )
        assertEquals(listOf(MarkdownPart.Figure("x")), splitFigures("![[x]]"))
    }

    @Test
    fun aMarkInCodeOrInALineStaysText() {
        for (text in listOf("see ![[x]]", "![[x]] here", "```\n![[x]]\n```", "~~~\n![[x]]\n~~~", "`a\n![[x]]\nb`")) {
            assertEquals(listOf(MarkdownPart.Text(text)), splitFigures(text))
        }
        assertTrue("after code", MarkdownPart.Figure("x") in splitFigures("```\na\n```\n![[x]]"))
        assertTrue("after a tick that never closes", MarkdownPart.Figure("x") in splitFigures("a ` b\n\n![[x]]"))
    }

    @Test
    fun figuresComeBetweenTheText() {
        val page = page("read")
        val from = page.blocks.indexOfFirst { it.type == "md" }
        assertEquals(listOf("md", "figure", "md", "locked", "figure"), page.blocks.drop(from).take(5).map { it.type })
        assertEquals(listOf("path", "slider"), page.figureIds)
        assertEquals(listOf(false, true), page.blocks.filter { it.type == "figure" }.map { it.live })
        assertEquals("a caption can have math", 1, page.blocks.first { it.type == "figure" }.math.size)
    }

    @Test
    fun aFigureOfALockedSolutionNeverReachesThePage() {
        assertEquals(listOf("path"), page("p").figureIds)
        assertFalse("answer" in page("p").blocks.toString())
        val check = CourseCheck("sec", chapterSourceId("sde", "ito"), "one", listOf(ProblemResult("p", false)), checkedAt = 1)
        assertEquals(listOf("path", "answer"), page("p", note.copy(checks = mapOf("one" to check))).figureIds)

        assertEquals(emptyList<String>(), page("example").figureIds)
        val open = CoursePlace("example", shownExamples = setOf("example"))
        assertEquals(listOf("example-answer"), page("example", place = open).figureIds)
        assertEquals("not without a try", emptyList<String>(), page("example", note.copy(pages = emptyList()), open).figureIds)
    }

    @Test
    fun aStoppedFigureIsReplacedUntilItIsCorrected() {
        val stopped = setOf(live("slider"))
        assertEquals(listOf("path"), page("read", stopped = stopped).figureIds)
        assertTrue(page("read", stopped = stopped).blocks.any { it.text == "This figure stopped responding." })
        val corrected = chapter.copy(figures = chapter.figures.map { if (it.isLive) it.copy(code = "<script>1</script>") else it })
        assertEquals(listOf("path", "slider"), page("read", note.copy(chapter = corrected), stopped = stopped).figureIds)
    }

    @Test
    fun onlyFiguresOfTheDrawnPagesAreServed() {
        val server = FigureServer()
        val first = server.show(listOf(drawn("a"), live("b")), listOf(drawn("c"), live("d")), FigurePage.DARK)
        assertEquals("an interactive neighbour doesn't run", setOf("a", "b", "c"), first.keys)
        assertTrue(first.values.all { server.isServed(it) && server.response(it) != null })
        for (other in listOf("/course/figure/", "/course/figure/a", "/course/action/1/0", "/course/page.html", "")) {
            assertFalse(other, server.isServed(other))
            assertNull(other, server.response(other))
        }

        val second = server.show(listOf(drawn("c")), listOf(drawn("a"), live("b")), FigurePage.DARK)
        assertEquals("a frame doesn't load again", first["a"] to first["c"], second["a"] to second["c"])
        assertNull("it stops when its page is left", server.response(first.getValue("b")))
    }

    @Test
    fun addressesCantBeGuessedAndChangeWithTheColors() {
        val server = FigureServer()
        val dark = server.show(listOf(drawn("a"), drawn("b")), emptyList(), FigurePage.DARK)
        assertTrue(dark.values.all { Regex("/course/figure/[0-9a-f]{32}").matches(it) } && dark.values.toSet().size == 2)
        val light = server.show(listOf(drawn("a")), emptyList(), FigurePage.LIGHT)
        assertNotEquals(dark["a"], light["a"])
        assertNull(server.response(dark.getValue("a")))
        assertTrue("--bg:#ffffff" in server.response(light.getValue("a"))!!.html)
    }

    @Test
    fun anInteractiveFigureStopsWhileTheCourseIsClosed() {
        val server = FigureServer()
        val shown = server.show(listOf(drawn("a"), live("b")), emptyList(), FigurePage.DARK)
        server.stopLive()
        assertNull(server.response(shown.getValue("b")))
        val again = server.show(listOf(drawn("a"), live("b")), emptyList(), FigurePage.DARK)
        assertEquals(shown["a"], again["a"])
        assertNotEquals(shown["b"], again["b"])
    }

    @Test
    fun theHeaderKeepsEveryFigureInASandbox() {
        val drawn = FigureServer.policy(FigureKind.DRAWN)
        assertTrue(drawn.startsWith("sandbox; default-src 'none'") && "script" !in drawn)
        val live = FigureServer.policy(FigureKind.INTERACTIVE)
        assertTrue(live.startsWith("sandbox allow-scripts; default-src 'none'") && "same-origin" !in live)
    }

    @Test
    fun theFigureThatEndedTheWebProcessIsStopped() {
        val read = page("read")
        val problem = page("p")
        assertEquals(setOf(live("slider")), figuresToStop(shownForMs = 500, read, listOf(problem)))
        assertEquals("long after", emptySet<CourseFigure>(), figuresToStop(shownForMs = 60_000, read, emptyList()))
        assertEquals("only drawn ones there", setOf(drawn("path"), live("slider")), figuresToStop(500, problem, listOf(read)))
    }

    @Test
    fun aPageKeepsItsScrollPositionUntilItIsOpenedAnew() {
        val state = CoursePanelState()
        state.openAt(note, "p")
        val key = page("p").key
        state.onScrolled(key, 700)
        state.close()
        state.openAt(note, "p")
        assertEquals("back from the canvas", 700, state.scrollOf(key))
        state.openContents("sec")
        state.closeContents(note)
        assertEquals("back from the contents", 700, state.scrollOf(key))
        state.turn(note, -1)
        state.turn(note, 1)
        assertEquals("a turned page starts at the top", 0, state.scrollOf(key))
    }
}
