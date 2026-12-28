package com.whiteboard2.calc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun ocrDigitsSeparatedBySpacesFormOneNumber() = assertTranspiles(
        """2 5""" to """25""",
        """1 0 0""" to """100""",
        """1 . 5""" to """1.5""",
        """. 5""" to """0.5""",
        """5 .""" to """5""",
        """\frac { 1 2 } { 5 }""" to """12/5""",
        """x ^ { 1 0 }""" to """x^10""",
        """2 5 + 1 7 =""" to """25 + 17""",
        """1 , 0 0 0""" to """1000""",
        """1{,}000{,}000""" to """1000000""",
        """\max ( 1 , 2 0 0 )""" to """Max[1, 200]""",
        """\log _ 2 8""" to """Log[2, 8]""",
        """x _ { 1 2 } + 3""" to """x12 + 3""",
    )

    @Test
    fun notationThatUsedToBeDropped() = assertTranspiles(
        """2[x+1]""" to """2*(x + 1)""",
        """(x+1)[x-1]""" to """(x + 1)*(x - 1)""",
        """2 \{ x + 1 \}""" to """2*(x + 1)""",
        """\{1,2\}""" to """{1, 2}""",
        """\max\{1,2\}""" to """Max[1, 2]""",
        """\left \{ 1 , 2 \right \}""" to """{1, 2}""",
        """0<x<5""" to """0 < x < 5""",
        """x=y=3""" to """Solve[x == y == 3]""",
        """x^2^3""" to """x^(2^3)""",
        """f'(x)""" to """f'[x]""",
        """f^{\prime}(x)""" to """f'[x]""",
        """f ^ { \prime \prime } ( x )""" to """f''[x]""",
        """50\%""" to """50/100""",
        """5 0 \% \cdot 8 0""" to """50/100*80""",
        """5!=120""" to """Solve[5! == 120]""",
        """(3!)!""" to """(3!)!""",
        """f^2(x)""" to """f[x]^2""",
        """f^{(2)}(x)""" to """Derivative[2][f][x]""",
        """\|v\|""" to """Norm[v]""",
        """|x||y|""" to """Abs[x]*Abs[y]""",
        """7 \bmod 3""" to """Mod[7, 3]""",
    )

    @Test
    fun bareFunctionArgumentsStopAtExplicitOperators() = assertTranspiles(
        """\sin x \cdot \cos x""" to """Sin[x]*Cos[x]""",
        """\sin x / x""" to """Sin[x]/x""",
        """\sin x \cdot 2""" to """Sin[x]*2""",
        """\sin 2x""" to """Sin[2*x]""",
        """\sin 2 \pi x""" to """Sin[2*Pi*x]""",
        """\sin 2(x+1)""" to """Sin[2*(x + 1)]""",
        """\sin x (x+1)""" to """Sin[x]*(x + 1)""",
        """\sin x e^{x}""" to """Sin[x]*E^x""",
        """\ln x + 1""" to """Log[x] + 1""",
        """\sin { x } + 1""" to """Sin[x] + 1""",
        """\cos 2 \pi \frac{x}{3}""" to """Cos[2*Pi*x/3]""",
    )

    @Test
    fun ocrArrayMatrices() = assertTranspiles(
        """\left[\begin{array}{cc}1&2\\3&4\end{array}\right]""" to """{{1, 2}, {3, 4}}""",
        """\left( \begin{array} { c c } { 1 } & { 2 } \\ { 3 } & { 1 0 } \\ \end{array} \right)""" to """{{1, 2}, {3, 10}}""",
        """\left| \begin{array} { c c } { 1 } & { 2 } \\ { 3 } & { 4 } \end{array} \right|""" to """Det[{{1, 2}, {3, 4}}]""",
        """\begin{array}[t]{c|c}1&2\\\hline 3&4\end{array}""" to """{{1, 2}, {3, 4}}""",
        """\det\begin{pmatrix}1&2\\3&4\end{pmatrix}""" to """Det[{{1, 2}, {3, 4}}]""",
    )

    @Test
    fun commonCommandsAreTranslated() = assertTranspiles(
        """x=\pm 2""" to """x = {2, -2}""",
        """x^2 = \pm 4""" to """Solve[x^2 == 4 || x^2 == -4]""",
        """\frac{-1 \pm \sqrt{5}}{2}""" to """{(-1 + Sqrt[5])/2, (-1 - Sqrt[5])/2}""",
        """\hat{x} + \vec { v }""" to """xHat + vVec""",
        """\sin 30^\circ""" to """Sin[30*Degree]""",
        """\sin(3 0 ^ { \circ })""" to """Sin[30*Degree]""",
        """\Gamma(5)""" to """Gamma[5]""",
        """\operatorname{rank}(A)""" to """MatrixRank[A]""",
        """\operatorname { a r c s i n h } ( 1 )""" to """ArcSinh[1]""",
        """\partial_x x^2""" to """D[x^2, x]""",
        """\mid x \mid""" to """Abs[x]""",
        """\mathbf{x} + {\bf y}""" to """x + y""",
    )

    @Test
    fun nestedIntegralsAndDifferentialsInNumerators() = assertTranspiles(
        """\int_0^1\int_0^1 x y dx dy""" to """Integrate[Integrate[x*y, {x, 0, 1}], {y, 0, 1}]""",
        """\int _ { 0 } ^ { 1 } \int _ { 0 } ^ { x } x y \, d y \, d x""" to """Integrate[Integrate[x*y, {y, 0, x}], {x, 0, 1}]""",
        """\int_0^1 x \int_0^x y dy dx""" to """Integrate[x*Integrate[y, {y, 0, x}], {x, 0, 1}]""",
        """\int \frac{x dx}{1+x^2}""" to """Integrate[x/(1 + x^2), x]""",
        """\int \frac{dx}{x} + 1""" to """Integrate[1/x, x] + 1""",
        """\int_0^1 \int_0^1 \frac{dx dy}{1 + x y}""" to """Integrate[Integrate[1/(1 + x*y), {x, 0, 1}], {y, 0, 1}]""",
        """\iint x y dx dy""" to """Integrate[Integrate[x*y, x], y]""",
        """\int \sin x {\rm d}x""" to """Integrate[Sin[x], x]""",
        """\int x \mathrm{dx}""" to """Integrate[x, x]""",
        """\int x dx + \int y dy""" to """Integrate[x, x] + Integrate[y, y]""",
    )

    @Test
    fun systemsConstantsNamesAndDerivatives() = assertTranspiles(
        """\begin{cases} x+y=3 \\ x-y=1 \end{cases}""" to """Solve[{x + y == 3, x - y == 1}]""",
        """\begin{aligned} x+y &= 3 \\ x-y &= 1 \end{aligned}""" to """Solve[{x + y == 3, x - y == 1}]""",
        """\left\{ \begin{array} { l } { x + y = 3 } \\ { x - y = 1 } \end{array} \right.""" to """Solve[{x + y == 3, x - y == 1}]""",
        """x+y=3, x-y=1""" to """Solve[{x + y == 3, x - y == 1}]""",
        """f(x) = \begin{cases} x^2 & \text{if } x<0 \\ x & \text{otherwise} \end{cases}""" to """f[x_] := Piecewise[{{x^2, x < 0}, {x, True}}]""",
        """e^{i\pi}""" to """E^(I*Pi)""",
        """\sum_{i=1}^{3} a_i""" to """Sum[a[i], {i, 1, 3}]""",
        """\sum_{i=1}^{3} i x^{i}""" to """Sum[i*x^i, {i, 1, 3}]""",
        """f(i) = 2i""" to """f[i_] := 2*i""",
        """a_{n+1}""" to """a[n + 1]""",
        """x_i""" to """xSubi""",
        """x_{max}""" to """xmax""",
        """E = mc^2""" to """eUpper = m*c^2""",
        """N = 5""" to """nUpper = 5""",
        """C + D""" to """cUpper + dUpper""",
        """\frac12""" to """1/2""",
        """\frac 1 2""" to """1/2""",
        """\log 100""" to """Log[10, 100]""",
        """\ln 100""" to """Log[100]""",
        """\frac{dy}{dx}""" to """Dt[y, x]""",
        """dy/dx""" to """Dt[y, x]""",
        """d/dx (x^2)""" to """D[x^2, x]""",
        """\frac{\partial^2}{\partial x \partial y} (x^2 y^2)""" to """D[x^2*y^2, x, y]""",
    )

    @Test
    fun partlyUnderstoodMathIsAnErrorWithoutWoxi() {
        val inputs = listOf(
            """x+""",
            """(x+1""",
            """x+1)""",
            """\frac{1}{2""",
            """x \approx 2""",
            """\textsc{x}""",
            """\underbrace{\int}""",
            """\cdots""",
            """\operatorname{foo}(x)""",
            """1,5""",
            """(1,2)""",
            """[0,1)""",
            """1.2.3""",
            """x^23""",
            """\int x^2""",
            """\int_0^1 dx x""",
            """\int_0 x dx""",
            """\int x dx dy""",
            """\int_0^1\int_0^1 x dx""",
            """\sum_i x_i""",
            """\sum_{i=1} i""",
            """\lim x""",
            """= 5""",
            """x = 1 = """,
            """\begin{pmatrix}1&2\\3\end{pmatrix}""",
            """\begin{pmatrix}1&2\\3&\end{pmatrix}""",
            """\begin{pmatrix}1&2""",
            """\sin""",
            """i = 5""",
            """e = 3""",
            """\pi = 3""",
            """x ; y""",
            """x @ y""",
            """y' + y""",
            """x \in A""",
            """2 \quad 3""",
            """a & b""",
            """\frac{d}{dx}""",
            """\frac{d^2 y}{dx}""",
            """\{1,2\} + 1""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix} + 1""",
            """\frac{1}{\begin{pmatrix}1&2\\3&4\end{pmatrix}}""",
            """\sin\begin{pmatrix}1&2\\3&4\end{pmatrix}""",
            """x = 1 \text{ and } y = 2""",
            """\sin(1,2)""",
            """x_{""",
            """^2""",
            """\bar{x+y}""",
        )
        for (latex in inputs) {
            for (modifier in listOf(CalcModifier.AUTO, CalcModifier.NUMERIC)) {
                val result = LatexToWoxiTranspiler.analyze(latex, modifier)
                assertNotNull(result.parseError, "`$latex` -> `${result.woxiInput}`")
                assertEquals("", result.woxiInput)
                assertEquals("", result.baseWoxi)
                assertTrue(result.suggestedActions.isEmpty())
            }
        }
        assertNull(LatexToWoxiTranspiler.analyze("x + 1").parseError)
        assertNull(LatexToWoxiTranspiler.analyze("  ").parseError)
    }

    @Test
    fun matrixAlgebraIsNotElementwise() {
        val cases = listOf(
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}\begin{pmatrix}1&2\\3&4\end{pmatrix}""" to """{{1, 2}, {3, 4}} . {{1, 2}, {3, 4}}""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix} \cdot \begin{pmatrix}1&2\\3&4\end{pmatrix}""" to """{{1, 2}, {3, 4}} . {{1, 2}, {3, 4}}""",
            """2\begin{pmatrix}1&2\\3&4\end{pmatrix}""" to """2*{{1, 2}, {3, 4}}""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}^{-1}""" to """Inverse[{{1, 2}, {3, 4}}]""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}^T""" to """Transpose[{{1, 2}, {3, 4}}]""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}^{\top}""" to """Transpose[{{1, 2}, {3, 4}}]""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}^2""" to """MatrixPower[{{1, 2}, {3, 4}}, 2]""",
            """\begin{pmatrix}1&2\\3&4\end{pmatrix}+\begin{pmatrix}1&2\\3&4\end{pmatrix}""" to """{{1, 2}, {3, 4}} + {{1, 2}, {3, 4}}""",
            """e^{\begin{pmatrix}1&2\\3&4\end{pmatrix}}""" to """MatrixExp[{{1, 2}, {3, 4}}]""",
            """\left|\begin{pmatrix}1&2\\3&4\end{pmatrix} - \lambda I\right|""" to """Det[{{1, 2}, {3, 4}} - lambda*IdentityMatrix[Length[{{1, 2}, {3, 4}}]]]""",
            """A B""" to """A . B""",
            """2 A B""" to """(2*A) . B""",
            """A(B+A)""" to """A . (B + A)""",
            """A^T A""" to """Transpose[A] . A""",
            """A^{-1} B""" to """Inverse[A] . B""",
            """A^2""" to """MatrixPower[A, 2]""",
            """(A B)^T""" to """Transpose[A . B]""",
            """|A|""" to """Det[A]""",
            """C = A B""" to """cUpper = A . B""",
            """x A""" to """x*A""",
            """x (A B)""" to """x*(A . B)""",
        )
        for ((latex, woxi) in cases) {
            assertEquals(woxi, LatexToWoxiTranspiler.transpile(latex, knownMatrices = setOf("A", "B")), latex)
        }
        // Unknown capitals are ordinary variables, except next to a transpose
        assertEquals("P*V", LatexToWoxiTranspiler.transpile("P V"))
        assertEquals("Transpose[A] . A", LatexToWoxiTranspiler.transpile("A^T A"))
        assertEquals(CalcExpressionKind.MATRIX, LatexToWoxiTranspiler.analyze("A B", knownMatrices = setOf("A", "B")).kind)
    }

    @Test
    fun knownMatricesAreFoundAcrossCells() {
        fun cell(order: Int, latex: String, override: String? = null) = CalcCell(
            id = "c$order",
            order = order,
            latex = latex,
            woxiInput = LatexToWoxiTranspiler.transpile(latex),
            woxiOverride = override,
        )
        val cells = listOf(
            cell(0, "B = A^2"),
            cell(1, """A = \begin{pmatrix}1&2\\3&4\end{pmatrix}"""),
            cell(2, "x = 5"),
            cell(3, "", override = "M = Inverse[{{1, 2}, {3, 4}}]"),
            cell(4, "d = \\det A"),
        )
        assertEquals(setOf("A", "B", "M"), LatexToWoxiTranspiler.knownMatricesIn(cells))
        assertEquals(setOf("M"), LatexToWoxiTranspiler.knownMatricesIn(cells, excludeCellId = "c1"))
    }

    @Test
    fun systemsStayEquationsWhenReclassified() {
        val base = LatexToWoxiTranspiler.analyze("x+y=3, x-y=1").baseWoxi
        assertEquals(CalcExpressionKind.EQUATION, LatexToWoxiTranspiler.classifyWoxi(base))
        assertEquals("NSolve[{x + y == 3, x - y == 1}]", LatexToWoxiTranspiler.applyModifier(base, CalcModifier.NSOLVE))
    }

    @Test
    fun damagedInputNeverThrowsAndNeverGivesUnbalancedWoxi() {
        val samples = listOf(
            """\int _ { 0 } ^ { 1 } \frac { x d x } { 1 + x ^ { 2 } } + \sum _ { i = 1 } ^ { n } a _ { i } \cdot 1 , 0 0 0""",
            """f ^ { \prime } ( x ) = \left\{ \begin{array} { l l } { x ^ { 2 } } & { x < 0 } \\ { x } & { x \ge 0 } \end{array} \right.""",
            """\left| \begin{array} { c c } { 1 } & { 2 } \\ { 3 } & { 4 } \end{array} - \lambda I \right| = \pm \sqrt [ 3 ] { 8 }""",
            """\frac { d ^ { 2 } y } { d x ^ { 2 } } + { \rm d } y / d x + \lim _ { x \to 0 ^ { + } } \sin ^ { - 1 } x + \hat { x } !""",
            """\operatorname { r a n k } ( A ) A ^ { T } + \lfloor x \rfloor + \max \{ 1 , 2 \} + 5 0 \% + \| v \| - . 5""",
        )
        for (sample in samples) {
            val words = sample.split(" ")
            val variants = words.indices.flatMap { i ->
                listOf(words.take(i), words.drop(i), words.filterIndexed { j, _ -> j != i }, words.take(i) + words[i] + words.drop(i))
            }
            for (variant in variants) {
                val latex = variant.joinToString(" ")
                val woxi = LatexToWoxiTranspiler.analyze(latex).woxiInput
                val open = ArrayDeque<Char>()
                for (c in woxi) {
                    when (c) {
                        '(', '[', '{' -> open.addLast(c)
                        ')' -> assertEquals('(', open.removeLastOrNull(), "$latex -> $woxi")
                        ']' -> assertEquals('[', open.removeLastOrNull(), "$latex -> $woxi")
                        '}' -> assertEquals('{', open.removeLastOrNull(), "$latex -> $woxi")
                    }
                }
                assertTrue(open.isEmpty(), "$latex -> $woxi")
            }
        }
    }

    private fun assertTranspiles(vararg cases: Pair<String, String>) {
        for ((latex, woxi) in cases) {
            val result = LatexToWoxiTranspiler.analyze(latex)
            assertNull(result.parseError, latex)
            assertEquals(woxi, result.woxiInput, latex)
        }
    }
}
