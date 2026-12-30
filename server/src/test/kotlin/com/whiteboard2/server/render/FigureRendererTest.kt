package com.whiteboard2.server.render

import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.FigureKind
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FigureRendererTest {
    init {
        System.setProperty("java.awt.headless", "true")
    }

    private fun figure(inside: String, viewBox: String = "0 0 720 320") =
        CourseFigure("f", caption = "c", code = """<svg viewBox="$viewBox" width="10" height="10">$inside</svg>""")

    private fun image(png: ByteArray?): BufferedImage = ImageIO.read(ByteArrayInputStream(assertNotNull(png)))

    /** The color at a point given in CSS pixels. */
    private fun BufferedImage.at(x: Int, y: Int): String = "#%06x".format(getRGB((x * 1.5).toInt(), (y * 1.5).toInt()) and 0xffffff)

    private fun BufferedImage.hasInk(x: Int, y: Int, w: Int, h: Int): Boolean {
        val background = getRGB(1, 1)
        return (x until x + w).any { cx -> (y until y + h).any { cy -> getRGB((cx * 1.5).toInt(), (cy * 1.5).toInt()) != background } }
    }

    @Test
    fun `everything the guide allows is drawn, in light and dark`() {
        val figure = figure(
            """
            <defs>
              <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto"><path d="M0 0L10 5L0 10z" fill="var(--accent)"/></marker>
              <linearGradient id="fade"><stop offset="0" stop-color="var(--accent)"/><stop offset="1" stop-color="var(--accent2)"/></linearGradient>
              <radialGradient id="ball"><stop offset="0" stop-color="var(--accent3)"/><stop offset="1" stop-color="var(--bg)"/></radialGradient>
              <clipPath id="cut"><rect x="300" y="20" width="50" height="50"/></clipPath>
              <pattern id="hatch" width="8" height="8" patternUnits="userSpaceOnUse"><path d="M0 8L8 0" stroke="var(--muted)"/></pattern>
            </defs>
            <rect x="20" y="20" width="100" height="50" fill="var(--accent2)"/>
            <rect x="140" y="20" width="140" height="50" fill="url(#fade)"/>
            <rect x="300" y="20" width="100" height="50" fill="var(--accent3)" clip-path="url(#cut)"/>
            <rect x="420" y="20" width="100" height="50" fill="var(--accent)" opacity="0.5"/>
            <rect x="540" y="20" width="100" height="50" fill="url(#hatch)" stroke="currentColor" stroke-width="4"/>
            <line x1="20" y1="100" x2="220" y2="100" stroke="var(--fg)" stroke-width="4" stroke-dasharray="20 20"/>
            <line x1="260" y1="100" x2="460" y2="100" stroke="var(--fg)" stroke-width="2" marker-end="url(#arrow)"/>
            <g transform="translate(560 100) rotate(45) scale(2)"><rect x="-10" y="-10" width="20" height="20" fill="var(--fg)"/></g>
            <path d="M20 200C100 120 180 280 260 200S420 120 500 200" fill="none" stroke="var(--accent)" stroke-width="3"/>
            <circle cx="620" cy="200" r="40" fill="url(#ball)"/>
            <text x="20" y="280" font-size="20" fill="var(--fg)">ΔW = αβ² <tspan dy="-6" font-size="14">2</tspan><tspan dy="6"> √h ≤ ∫σ dx → ℝ</tspan></text>
            <text x="700" y="280" font-size="20" fill="var(--fg)" text-anchor="end" font-weight="bold" font-family="serif">end</text>
            """,
        )
        assertEquals(emptyList(), CourseValidator.figureProblems(figure))
        val picture = FigureRenderer.draw(figure)
        assertEquals(emptyList(), picture.problems)
        val light = image(picture.light)
        val dark = image(picture.dark)
        System.getenv("WB2_FIGURE_OUT")?.let { File(it, "light.png").writeBytes(picture.light!!); File(it, "dark.png").writeBytes(picture.dark!!) }

        assertEquals(1080 to 480, light.width to light.height)
        assertEquals("#ffffff" to "#17181c", light.at(5, 5) to dark.at(5, 5))
        assertEquals("#1f6fb2" to "#7cb8f2", light.at(60, 40) to dark.at(60, 40))
        assertTrue(light.at(145, 40) != light.at(275, 40), "gradient")
        assertEquals("#2e7d4f" to "#ffffff", light.at(320, 40) to light.at(380, 40), "clip path")
        assertTrue(light.at(460, 40) !in setOf("#b3263e", "#ffffff"), "opacity")
        assertEquals("#1c1b1f" to "#ffffff", light.at(30, 100) to light.at(50, 100), "dashes")
        assertTrue(light.hasInk(446, 94, 10, 4), "arrow head")
        assertEquals("#1c1b1f", light.at(560, 122), "transform")
        assertEquals("#1c1b1f", light.at(540, 45), "current color")
        for (picture2 in listOf(light, dark)) {
            assertTrue(picture2.hasInk(20, 262, 200, 22), "text")
            assertTrue(picture2.hasInk(660, 262, 40, 20), "text that ends at x")
        }
    }

    @Test
    fun `the figure is centered in the page and keeps its shape`() {
        val picture = image(FigureRenderer.draw(figure("""<rect width="100" height="100" fill="var(--accent)"/>""", "0 0 100 100")).light)
        assertEquals("#ffffff", picture.at(190, 160))
        assertEquals("#b3263e", picture.at(210, 160))
        assertEquals("#b3263e", picture.at(510, 160))
        assertEquals("#ffffff", picture.at(530, 160))
    }

    @Test
    fun `what can't be drawn is reported`() {
        fun problems(inside: String) = FigureRenderer.draw(figure(inside)).problems.joinToString("\n")
        assertTrue("<switch>" in problems("<switch><g/></switch>"))
        assertTrue("baseline-shift" in problems("""<text><tspan baseline-shift="super">2</tspan></text>"""))
        assertTrue("text-decoration" in problems("""<text style="fill:red;text-decoration:underline">2</text>"""))
        assertTrue("#nope" in problems("""<rect fill="url(#nope)"/>"""))
        assertTrue("/etc/passwd" in problems("""<use href="/etc/passwd#x"/>"""))
        assertTrue("calc()" in problems("""<rect width="calc(1px + 2px)"/>"""))
        assertTrue("no font" in problems("<text>\uD83E\uDEFF\uE123</text>"))
        assertEquals("", problems("""<text style="fill:var(--fg)" x="5" y="50" aria-label="x">x &lt; y</text>"""))
    }

    @Test
    fun `broken and hostile code gives a reason and no picture`() {
        fun failure(code: String): String {
            val picture = FigureRenderer.draw(CourseFigure("f", caption = "c", code = code))
            assertNull(picture.light)
            assertNull(picture.dark)
            return picture.problems.single()
        }
        assertTrue("well-formed" in failure("""<svg viewBox="0 0 1 1"><g></svg>"""))
        assertTrue(
            "DOCTYPE" in failure("""<!DOCTYPE svg [<!ENTITY x SYSTEM "file:///etc/passwd">]><svg viewBox="0 0 1 1"><text>&x;</text></svg>"""),
        )
        // Each group shows the one before it ten times.
        val bomb = (1..12).joinToString("", """<g id="g0"><rect width="1" height="1"/></g>""") { i ->
            """<g id="g$i">""" + """<use href="#g${i - 1}"/>""".repeat(10) + "</g>"
        }
        assertTrue("more than 5000" in failure("""<svg viewBox="0 0 1 1">$bomb</svg>"""))
        assertTrue("shows itself" in failure("""<svg viewBox="0 0 1 1"><g id="a"><use href="#a"/></g></svg>"""))
        assertTrue("dasharray" in failure("""<svg viewBox="0 0 9 9"><path d="M0 0H7" stroke="red" style="stroke-dasharray:1e-30"/></svg>"""))
        assertTrue("above" in failure("""<svg viewBox="0 0 9 9"><rect width="1e30" height="1"/></svg>"""))
        assertTrue("numOctaves" in failure("""<svg viewBox="0 0 1 1"><filter id="f"><feTurbulence numOctaves="1e9"/></filter></svg>"""))
        val interactive = FigureRenderer.draw(CourseFigure("f", FigureKind.INTERACTIVE, "c", code = "<script></script>"))
        assertTrue("can't run" in interactive.problems.single())
    }
}
