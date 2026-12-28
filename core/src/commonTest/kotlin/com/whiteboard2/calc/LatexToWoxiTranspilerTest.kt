package com.whiteboard2.calc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LatexToWoxiTranspilerTest {

    @Test
    fun variableAndFunctionDefinitions() {
        assertEquals("a = 5", LatexToWoxiTranspiler.transpile("a = 5"))
        assertEquals("x1 = 3/2", LatexToWoxiTranspiler.transpile("""x_{1} = \frac{3}{2}"""))
        assertEquals("x1 = 3/2", LatexToWoxiTranspiler.transpile("x_{1} = 3/2"))
        assertEquals("alpha = Pi/4", LatexToWoxiTranspiler.transpile("""\alpha = \frac{\pi}{4}"""))
        assertEquals("f[x_] := x^2 + 1", LatexToWoxiTranspiler.transpile("f(x) = x^2 + 1"))
        assertEquals("g[x_, y_] := x + 2*y", LatexToWoxiTranspiler.transpile("g(x, y) = x + 2y"))
        assertEquals("f1[t_] := Sin[t]", LatexToWoxiTranspiler.transpile("""f_{1}(t) = \sin(t)"""))
    }

    @Test
    fun equationsVsAssignments() {
        assertEquals("Solve[x^2 - 4 == 0]", LatexToWoxiTranspiler.transpile("x^2 - 4 = 0"))
        assertEquals("Solve[2*x + 3 == 7]", LatexToWoxiTranspiler.transpile("2x + 3 = 7"))
        assertEquals("Solve[x + y == 10]", LatexToWoxiTranspiler.transpile("x + y = 10"))
        // Single symbol LHS that also appears on RHS -> equation, NOT assignment
        assertEquals("Solve[x == 2*x - 3]", LatexToWoxiTranspiler.transpile("x = 2x - 3"))
        // Explicit SOLVE modifier forces Solve even on simple `a = 5`
        assertEquals("Solve[a == 5]", LatexToWoxiTranspiler.transpile("a = 5", CalcModifier.SOLVE))
    }

    @Test
    fun fractionsPowersRootsTrigLogExpConstants() {
        assertEquals("(a + b)/(c + d)", LatexToWoxiTranspiler.transpile("""\frac{a + b}{c + d}"""))
        assertEquals("Sqrt[x + 1]", LatexToWoxiTranspiler.transpile("""\sqrt{x + 1}"""))
        assertEquals("Surd[8, 3]", LatexToWoxiTranspiler.transpile("""\sqrt[3]{8}"""))
        assertEquals("Sin[Pi/2] + Cos[0]", LatexToWoxiTranspiler.transpile("""\sin\left(\frac{\pi}{2}\right) + \cos(0)"""))
        assertEquals("Sin[x]^2 + Cos[x]^2", LatexToWoxiTranspiler.transpile("""\sin^2(x) + \cos^2(x)"""))
        assertEquals("ArcSin[x]", LatexToWoxiTranspiler.transpile("""\sin^{-1}(x)"""))
        assertEquals("Sin[x]*Cos[x]", LatexToWoxiTranspiler.transpile("""\sin x \cos x"""))
        assertEquals("Sinh[x] + Tanh[y]", LatexToWoxiTranspiler.transpile("""\sinh(x) + \tanh(y)"""))
        assertEquals("Log[E^3]", LatexToWoxiTranspiler.transpile("""\ln(e^3)"""))
        assertEquals("Log[10, 100]", LatexToWoxiTranspiler.transpile("""\log_{10}(100)"""))
        assertEquals("Log[2, 8]", LatexToWoxiTranspiler.transpile("""\log_2(8)"""))
        assertEquals("E^(-x)", LatexToWoxiTranspiler.transpile("""e^{-x}"""))
        assertEquals("Abs[-5]", LatexToWoxiTranspiler.transpile("""\left| -5 \right|"""))
        assertEquals("Binomial[5, 2]", LatexToWoxiTranspiler.transpile("""\binom{5}{2}"""))
        assertEquals("5!", LatexToWoxiTranspiler.transpile("5!"))
    }

    @Test
    fun calculusDerivativesIntegralsSumsProductsLimits() {
        assertEquals("D[x^3, x]", LatexToWoxiTranspiler.transpile("""\frac{d}{dx} x^3"""))
        assertEquals("D[x^3 + Sin[x], x]", LatexToWoxiTranspiler.transpile("""\frac{d}{dx} (x^3 + \sin(x))"""))
        assertEquals("D[x^3, {x, 2}]", LatexToWoxiTranspiler.transpile("""\frac{d^2}{dx^2} x^3"""))
        assertEquals("D[x^2*y + y^3, x]", LatexToWoxiTranspiler.transpile("""\frac{\partial}{\partial x} (x^2 y + y^3)"""))
        assertEquals("D[x^2, x]", LatexToWoxiTranspiler.transpile("""\frac{d(x^2)}{dx}"""))

        assertEquals("Integrate[x^2, x]", LatexToWoxiTranspiler.transpile("""\int x^2 \, dx"""))
        assertEquals("Integrate[x^2, {x, 0, 1}]", LatexToWoxiTranspiler.transpile("""\int_{0}^{1} x^2 dx"""))
        assertEquals("Integrate[Sin[x], {x, 0, Pi}]", LatexToWoxiTranspiler.transpile("""\int_0^\pi \sin(x) \mathrm{d}x"""))
        assertEquals("Integrate[1/x, x]", LatexToWoxiTranspiler.transpile("""\int \frac{dx}{x}"""))
        assertEquals("2*Integrate[x, {x, 0, 1}] + 1", LatexToWoxiTranspiler.transpile("""2 \int_0^1 x dx + 1"""))

        assertEquals("Sum[i^2, {i, 1, n}]", LatexToWoxiTranspiler.transpile("""\sum_{i=1}^{n} i^2"""))
        assertEquals("Product[k, {k, 1, 5}]", LatexToWoxiTranspiler.transpile("""\prod_{k=1}^{5} k"""))
        assertEquals("Limit[Sin[x]/x, x -> 0]", LatexToWoxiTranspiler.transpile("""\lim_{x \to 0} \frac{\sin x}{x}"""))
        assertEquals(
            """Limit[1/x, x -> 0, Direction -> "FromAbove"]""",
            LatexToWoxiTranspiler.transpile("""\lim_{x \to 0^+} \frac{1}{x}"""),
        )
        assertEquals("Limit[1/x, x -> Infinity]", LatexToWoxiTranspiler.transpile("""\lim_{x \to \infty} \frac{1}{x}"""))
    }

    @Test
    fun matricesDeterminantsAndImplicitMultiplication() {
        assertEquals(
            "{{1, 2}, {3, 4}}",
            LatexToWoxiTranspiler.transpile("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}"""),
        )
        assertEquals(
            "{{a, b}, {c, d}}",
            LatexToWoxiTranspiler.transpile("""\begin{bmatrix} a & b \\ c & d \end{bmatrix}"""),
        )
        assertEquals(
            "Det[{{1, 2}, {3, 4}}]",
            LatexToWoxiTranspiler.transpile("""\begin{vmatrix} 1 & 2 \\ 3 & 4 \end{vmatrix}"""),
        )
        assertEquals("2*x", LatexToWoxiTranspiler.transpile("2x"))
        assertEquals("(a + b)*(c + d)", LatexToWoxiTranspiler.transpile("(a+b)(c+d)"))
        assertEquals("x*(x + 1)", LatexToWoxiTranspiler.transpile("x(x+1)"))
        assertEquals("f[3]", LatexToWoxiTranspiler.transpile("f(3)"))
        assertEquals("p[2]", LatexToWoxiTranspiler.transpile("p(2)", knownFunctions = setOf("p")))
    }

    @Test
    fun modifiersAndContextAwareActionSuggestions() {
        assertEquals("N[Pi]", LatexToWoxiTranspiler.transpile("""\pi""", CalcModifier.NUMERIC))
        assertEquals("Simplify[(x^2 - 1)/(x - 1)]", LatexToWoxiTranspiler.transpile("""\frac{x^2 - 1}{x - 1}""", CalcModifier.SIMPLIFY))
        assertEquals("Factor[x^2 - 4]", LatexToWoxiTranspiler.transpile("x^2 - 4", CalcModifier.FACTOR))
        assertEquals("Expand[(x + 1)^3]", LatexToWoxiTranspiler.transpile("(x + 1)^3", CalcModifier.EXPAND))
        assertEquals("Det[{{1, 2}, {3, 4}}]", LatexToWoxiTranspiler.transpile("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.DET))
        assertEquals("Eigenvalues[{{1, 2}, {2, 1}}]", LatexToWoxiTranspiler.transpile("""\begin{pmatrix} 1 & 2 \\ 2 & 1 \end{pmatrix}""", CalcModifier.EIGENVALUES))
        assertEquals("Inverse[{{1, 2}, {3, 4}}]", LatexToWoxiTranspiler.transpile("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.INVERSE))
        assertEquals("Transpose[{{1, 2}, {3, 4}}]", LatexToWoxiTranspiler.transpile("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.TRANSPOSE))

        val assignRes = LatexToWoxiTranspiler.analyze("a = 5")
        assertEquals(CalcExpressionKind.ASSIGNMENT, assignRes.kind)
        assertEquals(
            listOf(CalcModifier.DEFINE, CalcModifier.SIMPLIFY, CalcModifier.NUMERIC),
            assignRes.suggestedActions.map { it.modifier },
        )

        val eqRes = LatexToWoxiTranspiler.analyze("x^2 - 4 = 0")
        assertEquals(CalcExpressionKind.EQUATION, eqRes.kind)
        assertEquals(
            listOf(CalcModifier.SOLVE, CalcModifier.NSOLVE, CalcModifier.SIMPLIFY, CalcModifier.FACTOR),
            eqRes.suggestedActions.map { it.modifier },
        )

        val matRes = LatexToWoxiTranspiler.analyze("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""")
        assertEquals(CalcExpressionKind.MATRIX, matRes.kind)
        assertEquals(
            listOf(CalcModifier.DET, CalcModifier.EIGENVALUES, CalcModifier.INVERSE, CalcModifier.TRANSPOSE, CalcModifier.EVAL),
            matRes.suggestedActions.map { it.modifier },
        )

        val calcRes = LatexToWoxiTranspiler.analyze("""\int_0^1 x^2 dx""")
        assertEquals(CalcExpressionKind.CALCULUS, calcRes.kind)
        assertEquals(
            listOf(CalcModifier.EVAL, CalcModifier.NUMERIC, CalcModifier.SIMPLIFY, CalcModifier.EXPAND),
            calcRes.suggestedActions.map { it.modifier },
        )

        val symRes = LatexToWoxiTranspiler.analyze("x^2 - 1")
        assertEquals(CalcExpressionKind.SYMBOLIC, symRes.kind)
        assertTrue(CalcModifier.FACTOR in symRes.suggestedActions.map { it.modifier })
        assertTrue(CalcModifier.SOLVE in symRes.suggestedActions.map { it.modifier })
        assertEquals("Solve[x^2 - 1 == 0]", symRes.suggestedActions.first { it.modifier == CalcModifier.SOLVE }.woxiExpression)

        val numActions = LatexToWoxiTranspiler.suggestActions("", "3/7 + Sqrt[2]")
        assertEquals(
            listOf(CalcModifier.EVAL, CalcModifier.NUMERIC, CalcModifier.SIMPLIFY),
            numActions.map { it.modifier },
        )

        // Direct Woxi classification & modifier overload (for manual Woxi overrides)
        assertEquals(CalcExpressionKind.FUNCTION_DEF, LatexToWoxiTranspiler.classifyWoxi("f[x_] := (x + 1)^2"))
        assertEquals("f[x_] := Expand[(x + 1)^2]", LatexToWoxiTranspiler.applyModifier("f[x_] := (x + 1)^2", CalcModifier.EXPAND))
        assertEquals("Solve[f[x] == (x + 1)^2]", LatexToWoxiTranspiler.applyModifier("f[x_] := (x + 1)^2", CalcModifier.SOLVE))
        assertEquals(CalcExpressionKind.MATRIX, LatexToWoxiTranspiler.classifyWoxi("{{1, 2}, {3, 4}}"))
        assertEquals("Det[{{1, 2}, {3, 4}}]", LatexToWoxiTranspiler.applyModifier("{{1, 2}, {3, 4}}", CalcModifier.DET))
        assertEquals("a = N[1/3]", LatexToWoxiTranspiler.applyModifier("a = 1/3", CalcModifier.NUMERIC))
    }
}
