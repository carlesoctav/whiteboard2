package com.whiteboard2.server.typst

import com.whiteboard2.server.mcp.EXAMPLE_BODY
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.io.ByteArrayInputStream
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
    fun `the example compiles and its picture is dark on white`() = runBlocking {
        val result = checker.check("body", EXAMPLE_BODY)
        assertTrue(result.checked)
        assertEquals(emptyList(), result.warnings)
        val picture = ImageIO.read(ByteArrayInputStream(assertNotNull(result.preview)))
        assertEquals(920, picture.width)
        assertEquals(Color.WHITE.rgb, picture.getRGB(0, 0))
        val darkest = (0 until picture.width).minOf { x -> (0 until picture.height).minOf { y -> Color(picture.getRGB(x, y)).green } }
        assertTrue(darkest < 80, "there is text on it")
    }

    @Test
    fun `errors name the line of the text itself`() {
        assertHas(error("First line.\n\nLet \$nope + x\$ be."), "nothing was saved", "Line 3", "unknown variable: nope", "Let \$nope + x\$ be.")
        assertHas(error("\$x"), "Line 1", "unclosed")
        assertHas(error("fine\n\$ \\frac{1}{2} + \\alpha \$"), "Line 2", "isn't LaTeX")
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
    fun `a text stays on its own page`() {
        assertHas(error("a\n#pagebreak()\nb"), "one page")
        assertHas(error("#set page(width: 100pt)\nb"), "one page")
        assertHas(error("   "), "empty")
        assertHas(error("a".repeat(30_001)), "Split it")
    }

    @Test
    fun `warnings are passed on and very long texts have no picture`() = runBlocking {
        val warned = checker.check("body", "One\n\n#text(font: \"No Such Font\")[x]")
        assertHas(warned.warnings.single(), "Line 3", "no such font")
        assertNull(checker.check("body", "line\n\n".repeat(400)).preview)
    }

    @Test
    fun `many at once all get an answer, and nothing stays behind`() = runBlocking {
        val before = leftovers()
        val results = (1..8).map { n -> async(Dispatchers.Default) { checker.check("body", "Text \$x_$n\$") } }.awaitAll()
        assertTrue(results.all { it.preview != null })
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
