package com.whiteboard2.server.typst

import com.whiteboard2.server.mcp.EXAMPLE_BODY
import com.whiteboard2.typst.TypstPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Needs Typst on the PATH, as the server does. */
class TypstCheckerTest {
    private val checker = TypstChecker()

    private fun error(text: String, checker: TypstChecker = this.checker): String = runBlocking {
        assertFailsWith<TypstException> { checker.check("body", text) }.message!!
    }

    private fun assertHas(message: String, vararg parts: String) =
        parts.forEach { assertTrue(it in message, "'$it' is missing in: $message") }

    @Test
    fun `the example compiles to HTML with a picture and filters experimental warning`() = runBlocking {
        val result = checker.check("body", EXAMPLE_BODY)
        assertTrue(result.checked)
        assertEquals(TypstPage.PREVIEW_WIDTH_PT * 2, picture(result).width)
        assertEquals(emptyList(), result.warnings)
    }

    @Test
    fun `interactive HTML explanation with button, script, style, frame and MathML compiles`() = runBlocking {
        val interactive = """
            #html.elem("style", ".btn{background:var(--accent);color:var(--bg);border:0;padding:6px 12px;border-radius:6px}")
            Let ${'$'}f(x) = integral_0^x t^2 dif t${'$'}.
            #html.elem("button", attrs: (id: "b", class: "btn"))[Step]
            #html.elem("canvas", attrs: (id: "c", width: "400", height: "240"))[]
            #html.frame(circle(radius: 15pt, stroke: rgb(accent)))
            #html.elem("script", ```js
            let n = 0;
            document.getElementById("b").addEventListener("click", () => {
              const ctx = document.getElementById("c").getContext("2d");
              ctx.fillText(String(++n), 10, 20);
            });
            ```.text)
        """.trimIndent()
        val result = checker.check("body", interactive)
        assertTrue(result.checked)
        assertNotNull(result.preview)
        assertEquals(emptyList(), result.warnings)
    }

    private fun picture(result: CheckedTypst): BufferedImage = ImageIO.read(result.preview!!.inputStream())

    private fun BufferedImage.colors(): Set<Int> = buildSet {
        for (y in 0 until height) for (x in 0 until width) add(getRGB(x, y) and 0xFFFFFF)
    }

    @Test
    fun `drawings are in the color of the text, and the picture shows the ones that aren't`() = runBlocking {
        val shapes = "line(length: 3cm), rect(), square(), circle(), ellipse(), polygon((0pt, 0pt), (9pt, 0pt), (9pt, 9pt)), " +
            "curve(curve.move((0pt, 0pt)), curve.line((40pt, 0pt))), table(columns: 2)[a][b], line(length: 1cm, stroke: 2pt)"
        val drawn = picture(checker.check("body", "#for shape in ($shapes) { html.frame(shape) }")).colors()
        assertTrue(0xECEBF0 in drawn)
        assertFalse(0x000000 in drawn, "nothing is black on the dark page")
        val own = picture(checker.check("body", "#html.frame[#rect(fill: rgb(\"#0000ff\")) #line(length: 3cm, stroke: 3pt + black)]")).colors()
        assertTrue(0x0000FF in own && 0x000000 in own, "a color of its own stays")
        assertFalse(0xECEBF0 in own, "and a filled shape gets no border")
    }

    @Test
    fun `parts that would be missing on the tablet are refused`() = runBlocking {
        for (part in listOf("#align(center)[x]", "#grid(columns: 2)[a][b]", "#circle()", "#place(dx: 1pt)[x]")) {
            assertHas(error("Fine.\n\n$part"), "nothing was saved", "#html.frame", "Line 3")
        }
        assertTrue(checker.check("body", "#html.frame(grid(columns: 2)[a][#align(center, circle())])").warnings.isEmpty())
        assertEquals(1, checker.check("body", "Done. #h(1fr) QED").warnings.size)
    }

    @Test
    fun `a text that is too long for a picture is still fine`() = runBlocking {
        val result = checker.check("body", "Line\n\n".repeat(400))
        assertTrue(result.checked)
        assertNull(result.preview)
    }

    @Test
    fun `errors name the line of the text itself using htmlLinesBefore`() {
        assertHas(error("First line.\n\nLet \$nope + x\$ be."), "nothing was saved", "Line 3", "unknown variable: nope", "Let \$nope + x\$ be.")
        assertHas(error("\$x"), "Line 1", "unclosed")
        assertHas(error("fine\n\$ \\frac{1}{2} + \\alpha \$"), "Line 2", "isn't LaTeX")
        assertHas(
            error("Line 1\nLine 2\nLine 3\n#html.elem(\"div\", attrs: (id: bad))[hi]"),
            "Line 4",
            "unknown variable: bad",
        )
    }

    @Test
    fun `packages fail at once with a clear message`() {
        val start = System.nanoTime()
        for (space in listOf("preview", "local")) {
            assertHas(error("#import \"@$space/cetz:0.3.0\"\nHello"), "The tablet is offline")
        }
        assertTrue(System.nanoTime() - start < 5_000_000_000, "nothing is downloaded")
    }

    @Test
    fun `a text without end is stopped`() {
        val start = System.nanoTime()
        val message = error("#for i in range(100000) { for j in range(100000) {} }", TypstChecker(timeLimitMs = 1500))
        assertHas(message, "took longer than")
        assertTrue(System.nanoTime() - start < 8_000_000_000)
        assertTrue(ProcessHandle.current().descendants().noneMatch { it.isAlive && it.info().command().orElse("").endsWith("typst") })
    }

    @Test
    fun `a text can't use all the memory`() {
        assertHas(error("#let s = \"0123456789\" * 1000000000\n#s.len()"), "memory")
    }

    @Test
    fun `a text can't read files`() {
        for (path in listOf("/etc/passwd", "../in.typ", "../../../../etc/passwd")) assertHas(error("#read(\"$path\")"), "Line 1")
        assertHas(error("#image(\"/etc/hostname\")"), "Line 1")
    }

    @Test
    fun `input size, emptiness, and compiled HTML size limits are enforced`() = runBlocking {
        assertHas(error("   "), "empty")
        assertHas(error("a".repeat(TypstChecker.MAX_LENGTH + 1)), "Split it")

        // A large interactive explanation (~50 KB, well inside MAX_LENGTH) compiles cleanly.
        val jsBody = (1..900).joinToString("\n") { "  state.push($it * 2); // combinatorial game step $it" }
        val largeInteractive = """
            #html.elem("style", ".arena{background:var(--surface);border:1px solid var(--border);padding:8px}")
            #html.elem("div", attrs: (class: "arena"))[Game state: ${'$'}G = \{G^L | G^R\}${'$'}]
            #html.elem("script", ```js
            const state = [];
            $jsBody
            ```.text)
        """.trimIndent()
        assertTrue(largeInteractive.length in 40_000..TypstChecker.MAX_LENGTH, "size was ${largeInteractive.length}")
        val ok = checker.check("body", largeInteractive)
        assertTrue(ok.checked)
        assertEquals(emptyList(), ok.warnings)

        // Compiled HTML larger than maxHtmlBytes is rejected cleanly.
        val tinyLimit = TypstChecker(maxHtmlBytes = 2_048)
        assertHas(error("hello ".repeat(600), tinyLimit), "larger than")
    }

    @Test
    fun `real warnings are passed on while experimental html warning is filtered`() = runBlocking {
        val warned = checker.check("body", "One\n\n#text(font: \"No Such Font\")[x]")
        assertEquals(1, warned.warnings.size, "warnings were: ${warned.warnings}")
        assertHas(warned.warnings.single(), "Line 3", "no such font")
        assertFalse("under active development" in warned.warnings.single())
    }

    @Test
    fun `many at once all get an answer, and nothing stays behind`() = runBlocking {
        val before = leftovers()
        val results = (1..8).map { n -> async(Dispatchers.Default) { checker.check("body", "Text \$x_$n\$") } }.awaitAll()
        assertTrue(results.all { it.checked && it.preview != null && it.warnings.isEmpty() })
        assertEquals(before, leftovers())
    }

    private fun leftovers() = File(System.getProperty("java.io.tmpdir")).list().orEmpty().filter { it.startsWith("wb2-typst-") }.toSet()

    @Test
    fun `without the program nothing is checked`() = runBlocking {
        val missing = TypstChecker("/no/such/typst")
        assertNull(missing.version())
        missing.logVersion()
        assertFalse(missing.check("body", "\$x").checked)
    }
}
