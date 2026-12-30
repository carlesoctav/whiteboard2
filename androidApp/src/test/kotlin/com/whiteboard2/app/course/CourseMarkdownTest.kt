package com.whiteboard2.app.course

import org.junit.Assert.assertEquals
import org.junit.Test

class CourseMarkdownTest {

    /** Shows marks as <0>, <1>... */
    private fun shown(source: String) = protectMath(source).text.replace('\uE000', '<').replace('\uE001', '>')
    private fun math(source: String) = protectMath(source).math

    @Test
    fun formulasKeepEveryCharacterThatMarkdownWouldChange() {
        val source = "Let \$a_1 * b_2 * c < d\$ and\n\$\$\\begin{pmatrix} 1 & 2 \\\\ 3 & 4 \\end{pmatrix}\$\$\nend."
        assertEquals("Let <0> and\n<1>\nend.", shown(source))
        assertEquals(
            listOf(
                MathSpan("a_1 * b_2 * c < d"),
                MathSpan("\\begin{pmatrix} 1 & 2 \\\\ 3 & 4 \\end{pmatrix}", display = true),
            ),
            math(source),
        )
    }

    @Test
    fun escapedDollarsAreMoney() {
        assertEquals("Pay \\\$5 or \\\$6, <0>", shown("Pay \\\$5 or \\\$6, \$x\$"))
        assertEquals(listOf(MathSpan("a = \\\$5")), math("\$a = \\\$5\$"))
    }

    @Test
    fun codeIsNotMath() {
        assertEquals("`\$HOME` <0> ``a ` \$b\$``", shown("`\$HOME` \$x\$ ``a ` \$b\$``"))
        val fence = "```\n\$x\$\n\n\$y\$\n```\n"
        assertEquals(fence + "<0>", shown("$fence\$z\$"))
    }

    @Test
    fun backticksThatNeverCloseAreNotCode() {
        assertEquals("a ` b <0>", shown("a ` b \$x\$"))
    }

    @Test
    fun aDollarThatNeverClosesStaysADollar() {
        assertEquals("costs \$5\n\nand <0>", shown("costs \$5\n\nand \$x\$"))
        assertEquals("\$\$ x", shown("\$\$ x"))
        assertEquals("\$\$", shown("\$\$"))
        assertEquals("ends with \\", shown("ends with \\"))
    }

    @Test
    fun marksInTheSourceCannotPointAtAFormula() {
        assertEquals("0 <0>", shown("\uE0000\uE001 \$x\$"))
    }
}
