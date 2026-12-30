package com.whiteboard2

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.Difficulty
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.ProblemUse
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.FigurePage
import com.whiteboard2.course.StepKind
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CourseTest {
    private fun problem(id: String, kind: ProblemKind, use: ProblemUse = ProblemUse.KP) = CourseProblem(
        id = id, kpId = "ito-1", kind = kind, use = use, difficulty = Difficulty.HARD,
        question = "Find \$d(W^3)\$.", solution = "$$3W^2\\,dW + 3W\\,dt$$", keyPoints = listOf("\$(dW)^2 = dt\$"),
    )

    private val chapter = CourseChapter(
        courseId = "sde", id = "ito", title = "Itô calculus", level = CourseLevel.GRADUATE,
        kps = listOf(
            CourseKp(
                "ito-1", "Itô for f(W)",
                steps = listOf(
                    CourseStep("why-dw-squared", StepKind.READ, "Why (dW)² stays", "Here \$(dW)^2 = dt\$."),
                    CourseStep("example-w-squared", StepKind.EXAMPLE, "Example", "Find \$d(W^2)\$.", "\$2W\\,dW + dt\$"),
                    CourseStep("a", StepKind.PROBLEM),
                    CourseStep("the-formula", StepKind.READ, "The formula", "In general."),
                ),
            ),
        ),
        problems = listOf(
            problem("a", ProblemKind.DO), problem("b", ProblemKind.WHY), problem("c", ProblemKind.BREAK), problem("d", ProblemKind.CONNECT),
            problem("r1", ProblemKind.DO, ProblemUse.REVIEW), problem("r2", ProblemKind.WHY, ProblemUse.REVIEW),
            problem("q1", ProblemKind.DO, ProblemUse.QUIZ), problem("q2", ProblemKind.WHY, ProblemUse.QUIZ), problem("q3", ProblemKind.PROVE, ProblemUse.QUIZ),
        ),
    )

    private fun errors(c: CourseChapter) = CourseValidator.validate(c).filter { it.isError }.map { it.path }

    @Test
    fun goodChapterPassesAndRoundTrips() {
        assertEquals(emptyList(), errors(chapter))
        // Its pages are tiny and it has no figure, which only gives warnings.
        assertEquals(
            listOf("ito/kp ito-1/step why-dw-squared/text", "ito/kp ito-1/step the-formula/text", "ito/kp ito-1"),
            CourseValidator.validate(chapter).map { it.path },
        )
        assertEquals(chapter, CourseChapter.fromJson(chapter.toJson()))
    }

    @Test
    fun brokenChaptersAreRejected() {
        assertTrue("ito/kp ito-1/problems" in errors(chapter.copy(problems = chapter.problems.filter { !it.kind.isUnderstanding || it.use != ProblemUse.KP })))
        assertTrue("ito/quiz" in errors(chapter.copy(problems = chapter.problems.filter { it.use != ProblemUse.QUIZ })))
        assertTrue("ito/kp ito-1/needs" in errors(chapter.copy(kps = chapter.kps.map { it.copy(needs = listOf("taylor")) })))
        assertTrue("ito/needs" in errors(chapter.copy(kps = chapter.kps.map { it.copy(needs = listOf("ito-1")) })))
        assertTrue("ito/problem a" in errors(chapter.copy(problems = chapter.problems + chapter.problems.first())))
        assertTrue("ito/problem b/key_points" in errors(chapter.copy(problems = chapter.problems.map { it.copy(keyPoints = emptyList()) })))
        fun withSteps(change: (List<CourseStep>) -> List<CourseStep>) =
            errors(chapter.copy(kps = chapter.kps.map { it.copy(steps = change(it.steps)) }))
        assertTrue("ito/kp ito-1/step the-formula/text" in withSteps { it.dropLast(1) + it.last().copy(text = "a <br/> b") })
        assertTrue("ito/kp ito-1/steps" in withSteps { steps -> steps.filter { it.kind != StepKind.EXAMPLE } })
        assertTrue("ito/kp ito-1/step q1" in withSteps { it + CourseStep("q1", StepKind.PROBLEM) })
        assertTrue("ito/step a" in withSteps { it + CourseStep("a", StepKind.PROBLEM) })
    }

    @Test
    fun problemsWithoutAPlaceComeLast() {
        assertEquals(
            listOf("why-dw-squared", "example-w-squared", "a", "the-formula", "b", "c", "d"),
            chapter.kpSteps("ito-1").map { it.id },
        )
    }

    @Test
    fun mathIsChecked() {
        for (good in listOf("costs \\$5 and \$x < y\$", "$$\\begin{aligned} a &= \\left(b\\right) \\end{aligned}$$", "\$\\{1,2\\}\$", "`$` is code", "\$\\leftarrow x\$", "no math")) {
            assertEquals(emptyList(), CourseValidator.mathProblems(good), good)
        }
        for (bad in listOf("costs $5", "\$\\frac{1}{2\$", "\$\\left( x\$", "$$\\begin{aligned} x$$", "\\(x\\)", "\$x \\label{a}\$", "$$ $$")) {
            assertTrue(CourseValidator.mathProblems(bad).isNotEmpty(), bad)
        }
    }

    @Test
    fun halfOfTheProblemsPasses() {
        fun check(vararg solved: Boolean) = CourseCheck("s", "course/sde/ito", "ito-1", solved.mapIndexed { i, s -> ProblemResult("$i", s) }, checkedAt = 1)
        assertTrue(check(true, true, false, false).passed)
        assertFalse(check(true, false, false, false).passed)
        assertFalse(check().passed)
    }

    @Test
    fun oldSectionAndPageOpsStillDecode() {
        val page = InternetSyncJson.decodeFromString(WbOpPayload.serializer(), """{"op":"upsert_page","section_id":"s","page_index":0,"page_id":"p"}""")
        assertEquals(WbOpPayload.UpsertPage("s", 0, "p"), page)
    }

    @Test
    fun courseSourcesNeverOpenAsPdf() {
        val course = Source("c", "Itô", kind = "course_chapter")
        assertEquals(null, Notebook("n", "N", sources = listOf(course), activeSourceSha256 = "c").activeSource)
        assertEquals("p", Notebook("n", "N", sources = listOf(course, Source("p", "book.pdf")), activeSourceSha256 = "c").activeSource?.sha256)
    }

    @Test
    fun figuresAreCheckedAndShownByTheirMark() {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\"><line x2=\"9\" y2=\"9\" stroke=\"var(--accent)\"/></svg>"
        val figure = CourseFigure("steps", caption = "Steps of size \$\\sqrt h\$", code = svg)
        fun with(figures: List<CourseFigure>, text: String) = chapter.copy(
            figures = figures,
            kps = chapter.kps.map { kp -> kp.copy(steps = kp.steps.map { if (it.id == "the-formula") it.copy(text = text) else it }) },
        )
        val shown = with(listOf(figure), "Look:\n\n![[steps]]\n\nThen.")
        assertEquals(emptyList(), errors(shown))
        assertEquals(setOf("steps"), shown.kpFigureIds("ito-1"))
        assertEquals(shown, CourseChapter.fromJson(shown.toJson()))
        assertTrue("ito/kp ito-1/step the-formula/text" in errors(with(emptyList(), "![[steps]]")))
        assertTrue("ito/kp ito-1/step the-formula/text" in errors(with(listOf(figure), "inside ![[steps]] a line")))

        fun bad(f: CourseFigure) = CourseValidator.figureProblems(f).isNotEmpty()
        assertEquals(emptyList(), CourseValidator.figureProblems(figure))
        for (code in listOf(
            "", "<p>no</p>", svg.replace("viewBox", "box"), svg.replace("<line", "<script>x</script><line"),
            svg.replace("<line", "<line onclick=\"x\""), svg.replace("accent", "nope"),
            svg.replace("<line", "<image href=\"https://example.com/a.png\"/><line"),
        )) assertTrue(bad(figure.copy(code = code)), code)
        assertTrue(bad(figure.copy(height = 5000)))
        val slider = figure.copy(kind = FigureKind.INTERACTIVE, code = "<input type=range><script>let a = 1 // two\n</script>")
        assertEquals(emptyList(), CourseValidator.figureProblems(slider))
        assertTrue(bad(slider.copy(code = "<script src=\"//cdn.example.com/x.js\"></script>")))
        assertTrue(bad(slider.copy(code = "<p>nothing moves</p>")))
        assertTrue("script-src" !in FigurePage.document(figure, FigurePage.DARK))
        assertTrue("script-src 'unsafe-inline'" in FigurePage.document(slider, FigurePage.DARK))
        assertTrue("#ff7a8c" in FigurePage.withColors(svg, FigurePage.DARK))
    }
}
