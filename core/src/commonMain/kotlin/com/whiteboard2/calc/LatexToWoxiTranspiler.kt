package com.whiteboard2.calc

enum class CalcExpressionKind {
    ASSIGNMENT,
    FUNCTION_DEF,
    EQUATION,
    MATRIX,
    CALCULUS,
    SYMBOLIC,
    NUMERIC,
    EMPTY,
}

data class CalcActionSuggestion(
    val modifier: CalcModifier,
    val label: String,
    val woxiExpression: String,
)

data class TranspileResult(
    val baseWoxi: String,
    val woxiInput: String,
    val kind: CalcExpressionKind,
    val suggestedActions: List<CalcActionSuggestion>,
    val definedSymbols: List<String>,
    val referencedSymbols: List<String>,
    /** Set when the LaTeX was not fully understood. [baseWoxi] and [woxiInput] are then empty. */
    val parseError: String? = null,
)

object LatexToWoxiTranspiler {

    fun transpile(
        latex: String,
        modifier: CalcModifier = CalcModifier.AUTO,
        knownFunctions: Set<String> = emptySet(),
        knownMatrices: Set<String> = emptySet(),
    ): String = analyze(latex, modifier, knownFunctions, knownMatrices).woxiInput

    fun analyze(
        latex: String,
        modifier: CalcModifier = CalcModifier.AUTO,
        knownFunctions: Set<String> = emptySet(),
        knownMatrices: Set<String> = emptySet(),
    ): TranspileResult {
        val cleaned = stripMathDelimiters(latex)
        if (cleaned.isBlank()) return emptyResult(parseError = null)
        val parsed = try {
            parseStatement(unwrapBraces(tokenize(cleaned)), ParseContext(knownFunctions, knownMatrices))
        } catch (e: LatexParseException) {
            return emptyResult(parseError = e.message)
        }
        val woxiInput = applyModifier(parsed.baseWoxi, parsed.kind, modifier)
        val suggestions = suggestActionsFor(parsed.baseWoxi, parsed.kind)
        val symInfo = CalcDependencyGraph.extractSymbols(woxiInput)
        return TranspileResult(
            baseWoxi = parsed.baseWoxi,
            woxiInput = woxiInput,
            kind = parsed.kind,
            suggestedActions = suggestions,
            definedSymbols = symInfo.definedSymbols,
            referencedSymbols = symInfo.referencedSymbols,
        )
    }

    private fun emptyResult(parseError: String?): TranspileResult = TranspileResult(
        baseWoxi = "",
        woxiInput = "",
        kind = CalcExpressionKind.EMPTY,
        suggestedActions = emptyList(),
        definedSymbols = emptyList(),
        referencedSymbols = emptyList(),
        parseError = parseError,
    )

    /**
     * Names that hold matrices in [cells]. Pass the result as `knownMatrices` so that products, powers and
     * transposes of named matrices use matrix algebra instead of elementwise arithmetic.
     */
    fun knownMatricesIn(cells: List<CalcCell>, excludeCellId: String? = null): Set<String> {
        val functions = CalcDependencyGraph.knownFunctionsIn(cells, excludeCellId)
        val result = LinkedHashSet<String>()
        // Repeat until stable: cells may use matrices that a later cell defines.
        do {
            val sizeBefore = result.size
            for (cell in cells) {
                if (cell.id == excludeCellId) continue
                val woxi = cell.effectiveWoxiInput
                val op = CalcDependencyGraph.findTopLevelAssignmentOp(woxi) ?: continue
                val name = woxi.substring(0, op.first).trim()
                if (name.isEmpty() || !name.all { it.isLetterOrDigit() }) continue
                val isMatrix = if (cell.woxiOverride == null && cell.latex.isNotBlank()) {
                    try {
                        parseStatement(unwrapBraces(tokenize(stripMathDelimiters(cell.latex))), ParseContext(functions, result)).isMatrix
                    } catch (e: LatexParseException) {
                        false
                    }
                } else {
                    val rhs = woxi.substring(op.first + op.second).trim()
                    isMatrixLiteral(rhs) || MATRIX_HEADS.any { rhs.startsWith("$it[") && rhs.endsWith("]") }
                }
                if (isMatrix) result.add(name)
            }
        } while (result.size > sizeBefore)
        return result
    }

    fun suggestActions(
        latex: String,
        baseWoxi: String,
        knownFunctions: Set<String> = emptySet(),
    ): List<CalcActionSuggestion> {
        val woxi = baseWoxi.trim()
        if (woxi.isEmpty()) {
            if (latex.isBlank()) return emptyList()
            return analyze(latex, CalcModifier.AUTO, knownFunctions).suggestedActions
        }
        val kind = classifyWoxi(woxi)
        return suggestActionsFor(woxi, kind)
    }

    fun applyModifier(
        baseWoxi: String,
        modifier: CalcModifier,
    ): String = applyModifier(baseWoxi, classifyWoxi(baseWoxi), modifier)

    fun applyModifier(
        baseWoxi: String,
        kind: CalcExpressionKind,
        modifier: CalcModifier,
    ): String {
        val expr = baseWoxi.trim()
        if (expr.isEmpty()) return ""

        return when (modifier) {
            CalcModifier.AUTO -> when (kind) {
                CalcExpressionKind.EQUATION -> if (expr.contains("==")) "Solve[$expr]" else expr
                else -> expr
            }
            CalcModifier.DEFINE, CalcModifier.EVAL -> expr
            CalcModifier.NUMERIC -> when (kind) {
                CalcExpressionKind.ASSIGNMENT, CalcExpressionKind.FUNCTION_DEF -> wrapAssignmentRhs(expr, "N")
                CalcExpressionKind.EQUATION -> "NSolve[$expr]"
                else -> "N[$expr]"
            }
            CalcModifier.SOLVE -> when (kind) {
                CalcExpressionKind.EQUATION -> "Solve[$expr]"
                CalcExpressionKind.ASSIGNMENT -> {
                    val eq = assignmentToEquation(expr)
                    "Solve[$eq]"
                }
                CalcExpressionKind.FUNCTION_DEF -> {
                    val eq = functionDefToEquation(expr)
                    "Solve[$eq]"
                }
                else -> "Solve[$expr == 0]"
            }
            CalcModifier.NSOLVE -> when (kind) {
                CalcExpressionKind.EQUATION -> "NSolve[$expr]"
                CalcExpressionKind.ASSIGNMENT -> "NSolve[${assignmentToEquation(expr)}]"
                CalcExpressionKind.FUNCTION_DEF -> "NSolve[${functionDefToEquation(expr)}]"
                else -> "NSolve[$expr == 0]"
            }
            CalcModifier.SIMPLIFY -> when (kind) {
                CalcExpressionKind.ASSIGNMENT, CalcExpressionKind.FUNCTION_DEF -> wrapAssignmentRhs(expr, "Simplify")
                else -> "Simplify[$expr]"
            }
            CalcModifier.FACTOR -> when (kind) {
                CalcExpressionKind.ASSIGNMENT, CalcExpressionKind.FUNCTION_DEF -> wrapAssignmentRhs(expr, "Factor")
                else -> "Factor[$expr]"
            }
            CalcModifier.EXPAND -> when (kind) {
                CalcExpressionKind.ASSIGNMENT, CalcExpressionKind.FUNCTION_DEF -> wrapAssignmentRhs(expr, "Expand")
                else -> "Expand[$expr]"
            }
            CalcModifier.DET -> if (expr.startsWith("Det[") && expr.endsWith("]")) expr else "Det[$expr]"
            CalcModifier.EIGENVALUES -> "Eigenvalues[$expr]"
            CalcModifier.INVERSE -> "Inverse[$expr]"
            CalcModifier.TRANSPOSE -> "Transpose[$expr]"
            CalcModifier.DERIVE -> "D[$expr, ${primaryVariable(expr)}]"
            CalcModifier.INTEGRATE -> "Integrate[$expr, ${primaryVariable(expr)}]"
        }
    }

    fun classifyWoxi(woxi: String): CalcExpressionKind {
        val trimmed = woxi.trim()
        if (trimmed.isEmpty()) return CalcExpressionKind.EMPTY

        val assignIdx = CalcDependencyGraph.findTopLevelAssignmentOp(trimmed)
        if (assignIdx != null) {
            val lhs = trimmed.substring(0, assignIdx.first).trim()
            return if (lhs.contains("[") && lhs.endsWith("]")) {
                CalcExpressionKind.FUNCTION_DEF
            } else {
                CalcExpressionKind.ASSIGNMENT
            }
        }
        if (hasTopLevelEquality(trimmed) || isEquationList(trimmed)) return CalcExpressionKind.EQUATION
        if (isMatrixLiteral(trimmed)) return CalcExpressionKind.MATRIX
        if (CALCULUS_PREFIXES.any { trimmed.startsWith(it) }) return CalcExpressionKind.CALCULUS

        val symInfo = CalcDependencyGraph.extractSymbols(trimmed)
        return if (symInfo.referencedSymbols.isNotEmpty()) {
            CalcExpressionKind.SYMBOLIC
        } else {
            CalcExpressionKind.NUMERIC
        }
    }

    private fun suggestActionsFor(
        baseWoxi: String,
        kind: CalcExpressionKind,
    ): List<CalcActionSuggestion> {
        if (baseWoxi.isBlank() || kind == CalcExpressionKind.EMPTY) return emptyList()
        return when (kind) {
            CalcExpressionKind.ASSIGNMENT, CalcExpressionKind.FUNCTION_DEF -> listOf(
                suggestion(CalcModifier.DEFINE, "Define", baseWoxi, kind),
                suggestion(CalcModifier.SIMPLIFY, "Simplify", baseWoxi, kind),
                suggestion(CalcModifier.NUMERIC, "N", baseWoxi, kind),
            )
            CalcExpressionKind.EQUATION -> listOf(
                suggestion(CalcModifier.SOLVE, "Solve", baseWoxi, kind),
                suggestion(CalcModifier.NSOLVE, "N[Solve]", baseWoxi, kind),
                suggestion(CalcModifier.SIMPLIFY, "Simplify", baseWoxi, kind),
                suggestion(CalcModifier.FACTOR, "Factor", baseWoxi, kind),
            )
            CalcExpressionKind.MATRIX -> listOf(
                suggestion(CalcModifier.DET, "Det", baseWoxi, kind),
                suggestion(CalcModifier.EIGENVALUES, "Eigenvalues", baseWoxi, kind),
                suggestion(CalcModifier.INVERSE, "Inverse", baseWoxi, kind),
                suggestion(CalcModifier.TRANSPOSE, "Transpose", baseWoxi, kind),
                suggestion(CalcModifier.EVAL, "Eval", baseWoxi, kind),
            )
            CalcExpressionKind.CALCULUS -> listOf(
                suggestion(CalcModifier.EVAL, "Eval", baseWoxi, kind),
                suggestion(CalcModifier.NUMERIC, "N", baseWoxi, kind),
                suggestion(CalcModifier.SIMPLIFY, "Simplify", baseWoxi, kind),
                suggestion(CalcModifier.EXPAND, "Expand", baseWoxi, kind),
            )
            CalcExpressionKind.SYMBOLIC -> {
                val v = primaryVariable(baseWoxi)
                listOf(
                    suggestion(CalcModifier.SIMPLIFY, "Simplify", baseWoxi, kind),
                    suggestion(CalcModifier.FACTOR, "Factor", baseWoxi, kind),
                    suggestion(CalcModifier.EXPAND, "Expand", baseWoxi, kind),
                    suggestion(CalcModifier.SOLVE, "Solve = 0", baseWoxi, kind),
                    suggestion(CalcModifier.DERIVE, "d/d$v", baseWoxi, kind),
                    suggestion(CalcModifier.INTEGRATE, "∫ d$v", baseWoxi, kind),
                    suggestion(CalcModifier.NUMERIC, "N", baseWoxi, kind),
                )
            }
            CalcExpressionKind.NUMERIC -> listOf(
                suggestion(CalcModifier.EVAL, "Eval", baseWoxi, kind),
                suggestion(CalcModifier.NUMERIC, "N", baseWoxi, kind),
                suggestion(CalcModifier.SIMPLIFY, "Simplify", baseWoxi, kind),
            )
            CalcExpressionKind.EMPTY -> emptyList()
        }
    }

    private fun suggestion(
        modifier: CalcModifier,
        label: String,
        baseWoxi: String,
        kind: CalcExpressionKind,
    ): CalcActionSuggestion = CalcActionSuggestion(
        modifier = modifier,
        label = label,
        woxiExpression = applyModifier(baseWoxi, kind, modifier),
    )

    private fun primaryVariable(woxi: String): String {
        val refs = CalcDependencyGraph.extractSymbols(woxi).referencedSymbols
            .filter { it[0].isLowerCase() }
        for (preferred in PREFERRED_VARS) {
            if (preferred in refs) return preferred
        }
        return refs.firstOrNull() ?: "x"
    }

    private fun wrapAssignmentRhs(expr: String, wrapper: String): String {
        val op = CalcDependencyGraph.findTopLevelAssignmentOp(expr) ?: return "$wrapper[$expr]"
        val lhs = expr.substring(0, op.first).trim()
        val opStr = expr.substring(op.first, op.first + op.second)
        val rhs = expr.substring(op.first + op.second).trim()
        return "$lhs $opStr $wrapper[$rhs]"
    }

    private fun assignmentToEquation(expr: String): String {
        val op = CalcDependencyGraph.findTopLevelAssignmentOp(expr) ?: return "$expr == 0"
        val lhs = expr.substring(0, op.first).trim()
        val rhs = expr.substring(op.first + op.second).trim()
        return "$lhs == $rhs"
    }

    private fun functionDefToEquation(expr: String): String {
        val op = CalcDependencyGraph.findTopLevelAssignmentOp(expr) ?: return "$expr == 0"
        val lhs = expr.substring(0, op.first).trim().replace("_", "")
        val rhs = expr.substring(op.first + op.second).trim()
        return "$lhs == $rhs"
    }

    private fun hasTopLevelEquality(s: String): Boolean {
        var depth = 0
        var i = 0
        while (i < s.length - 1) {
            when (s[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                '=' -> if (depth == 0 && s[i + 1] == '=') return true
            }
            i++
        }
        return false
    }

    /** A system such as `{x + y == 3, x - y == 1}`. */
    private fun isEquationList(s: String): Boolean =
        s.startsWith("{") && s.endsWith("}") && !s.startsWith("{{") &&
            hasTopLevelEquality(s.substring(1, s.length - 1))

    private fun isMatrixLiteral(s: String): Boolean {
        if (!s.startsWith("{{") || !s.endsWith("}}")) return false
        var depth = 0
        for (i in s.indices) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0 && i < s.lastIndex) return false
                }
            }
        }
        return depth == 0
    }

    private fun stripMathDelimiters(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("$$") && s.endsWith("$$") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        } else if (s.startsWith("$") && s.endsWith("$") && s.length >= 2) {
            s = s.substring(1, s.length - 1).trim()
        } else if (s.startsWith("\\[") && s.endsWith("\\]") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        } else if (s.startsWith("\\(") && s.endsWith("\\)") && s.length >= 4) {
            s = s.substring(2, s.length - 2).trim()
        }
        return s
    }

    /** Raised when some part of the LaTeX is not understood; reported through [TranspileResult.parseError]. */
    private class LatexParseException(message: String) : Exception(message)

    private fun fail(message: String): Nothing = throw LatexParseException(message)

    // -------------------------------------------------------------------------
    // Lexer
    // -------------------------------------------------------------------------

    private enum class TokKind {
        NUMBER,
        IDENT,
        CMD,
        DOUBLE_BACKSLASH,
        LBRACE,
        RBRACE,
        LSET,
        RSET,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        PIPE,
        DOUBLE_PIPE,
        PLUS,
        MINUS,
        STAR,
        SLASH,
        CARET,
        UNDERSCORE,
        BANG,
        PRIME,
        PERCENT,
        DOT,
        COMMA,
        AMP,
        EQ,
        NEQ,
        LEQ,
        GEQ,
        LT,
        GT,
        COLON_EQ,
        EOF,
    }

    /** [spaced] marks a token that follows an explicit space command such as `\quad`. */
    private data class Tok(val kind: TokKind, val text: String, val spaced: Boolean = false)

    private val EOF_TOK = Tok(TokKind.EOF, "")

    private fun tokenize(input: String): List<Tok> =
        normalizeFontsAndPrimes(joinThousands(joinDigits(lex(input))))

    private fun lex(input: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val n = input.length
        var spaced = false

        fun add(kind: TokKind, text: String) {
            out.add(Tok(kind, text, spaced))
            spaced = false
        }

        while (i < n) {
            val c = input[i]
            if (c.isWhitespace()) {
                i++
                continue
            }
            if (c == '~') {
                spaced = true
                i++
                continue
            }
            if (c == '\\') {
                if (i + 1 >= n) fail("Incomplete expression")
                val next = input[i + 1]
                if (!next.isLetter()) {
                    i += 2
                    when (next) {
                        '\\' -> add(TokKind.DOUBLE_BACKSLASH, "\\\\")
                        ',', '!' -> {}
                        ';', ':', '>' -> spaced = true
                        '{' -> add(TokKind.LSET, "{")
                        '}' -> add(TokKind.RSET, "}")
                        '|' -> add(TokKind.DOUBLE_PIPE, "‖")
                        '%' -> add(TokKind.PERCENT, "%")
                        else -> if (next.isWhitespace()) spaced = true else fail("Unsupported symbol: \\$next")
                    }
                    continue
                }
                val start = i + 1
                var j = start
                while (j < n && input[j].isLetter()) j++
                val cmd = input.substring(start, j)
                i = j
                when (cmd) {
                    "left", "right", "middle", "big", "Big", "bigg", "Bigg",
                    "bigl", "bigr", "Bigl", "Bigr", "biggl", "biggr" -> {
                        // `\left.` and `\right.` are invisible delimiters
                        while (j < n && input[j].isWhitespace()) j++
                        if (j < n && input[j] == '.') i = j + 1
                    }
                    "displaystyle", "textstyle", "scriptstyle", "limits", "nolimits", "thinspace", "hline", "nonumber" -> {}
                    "quad", "qquad", "enspace", "space" -> spaced = true
                    "hspace" -> {
                        val close = input.indexOf('}', i)
                        if (close < 0) fail("Incomplete expression")
                        i = close + 1
                        spaced = true
                    }
                    "lvert", "rvert", "vert", "mid" -> add(TokKind.PIPE, "|")
                    "lVert", "rVert", "Vert" -> add(TokKind.DOUBLE_PIPE, "‖")
                    "lbrace" -> add(TokKind.LSET, "{")
                    "rbrace" -> add(TokKind.RSET, "}")
                    "lbrack" -> add(TokKind.LBRACKET, "[")
                    "rbrack" -> add(TokKind.RBRACKET, "]")
                    "prime" -> add(TokKind.PRIME, "'")
                    "neq", "ne" -> add(TokKind.NEQ, "!=")
                    "le", "leq", "leqslant" -> add(TokKind.LEQ, "<=")
                    "ge", "geq", "geqslant" -> add(TokKind.GEQ, ">=")
                    "lt" -> add(TokKind.LT, "<")
                    "gt" -> add(TokKind.GT, ">")
                    "cdot", "times", "ast" -> add(TokKind.STAR, "*")
                    "div" -> add(TokKind.SLASH, "/")
                    else -> add(TokKind.CMD, cmd)
                }
                continue
            }
            if (c in '0'..'9') {
                val start = i
                while (i < n && input[i] in '0'..'9') i++
                add(TokKind.NUMBER, input.substring(start, i))
                continue
            }
            if (c in 'a'..'z' || c in 'A'..'Z') {
                val matchedKeyword = matchAsciiMathKeyword(input, i)
                if (matchedKeyword != null) {
                    add(TokKind.CMD, matchedKeyword)
                    i += matchedKeyword.length
                } else {
                    add(TokKind.IDENT, c.toString())
                    i++
                }
                continue
            }
            val followedByEq = i + 1 < n && input[i + 1] == '='
            when (c) {
                '{' -> add(TokKind.LBRACE, "{")
                '}' -> add(TokKind.RBRACE, "}")
                '(' -> add(TokKind.LPAREN, "(")
                ')' -> add(TokKind.RPAREN, ")")
                '[' -> add(TokKind.LBRACKET, "[")
                ']' -> add(TokKind.RBRACKET, "]")
                '|' -> add(TokKind.PIPE, "|")
                '+' -> add(TokKind.PLUS, "+")
                '-' -> add(TokKind.MINUS, "-")
                '*' -> add(TokKind.STAR, "*")
                '/' -> add(TokKind.SLASH, "/")
                '^' -> add(TokKind.CARET, "^")
                '_' -> add(TokKind.UNDERSCORE, "_")
                '!' -> add(TokKind.BANG, "!") // `5!=120` is LaTeX for 5! = 120; not-equal is \neq
                '\'' -> add(TokKind.PRIME, "'")
                '%' -> add(TokKind.PERCENT, "%")
                '°' -> {
                    add(TokKind.CARET, "^")
                    add(TokKind.CMD, "circ")
                }
                '.' -> add(TokKind.DOT, ".")
                ',' -> add(TokKind.COMMA, ",")
                '&' -> add(TokKind.AMP, "&")
                ':' -> {
                    if (!followedByEq) fail("Unsupported symbol: :")
                    add(TokKind.COLON_EQ, ":=")
                    i++
                }
                '=' -> {
                    add(TokKind.EQ, if (followedByEq) "==" else "=")
                    if (followedByEq) i++
                }
                '<' -> {
                    if (followedByEq) add(TokKind.LEQ, "<=") else add(TokKind.LT, "<")
                    if (followedByEq) i++
                }
                '>' -> {
                    if (followedByEq) add(TokKind.GEQ, ">=") else add(TokKind.GT, ">")
                    if (followedByEq) i++
                }
                else -> fail("Unsupported symbol: $c")
            }
            i++
        }
        return out
    }

    private fun matchAsciiMathKeyword(input: String, pos: Int): String? =
        ASCII_MATH_KEYWORDS.firstOrNull { kw ->
            input.startsWith(kw, pos) && input.getOrNull(pos + kw.length)?.isLetter() != true
        }

    /** OCR writes `25` as `2 5` and `1.5` as `1 . 5`. */
    private fun joinDigits(tokens: List<Tok>): List<Tok> {
        val out = ArrayList<Tok>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            val startsWithDot = t.kind == TokKind.DOT && tokens.getOrNull(i + 1)?.kind == TokKind.NUMBER &&
                out.lastOrNull()?.kind != TokKind.NUMBER
            if (t.kind != TokKind.NUMBER && !startsWithDot) {
                // A final full stop carries no meaning
                if (t.kind != TokKind.DOT || i != tokens.lastIndex || i == 0) out.add(t)
                i++
                continue
            }
            // An unbraced argument is a single digit in LaTeX: `\log_2 8`, `\frac 1 2`
            val prev = out.lastOrNull()
            val isUnbracedArg = prev != null &&
                (prev.kind == TokKind.CARET || prev.kind == TokKind.UNDERSCORE || (prev.kind == TokKind.CMD && prev.text in DIGIT_ARG_CMDS))
            var text = if (startsWithDot) "0." + tokens[i + 1].text else t.text
            i += if (startsWithDot) 2 else 1
            while (!isUnbracedArg && i < tokens.size && !tokens[i].spaced) {
                val next = tokens[i]
                if (next.kind == TokKind.NUMBER) {
                    text += next.text
                    i++
                } else if (next.kind == TokKind.DOT && '.' !in text &&
                    tokens.getOrNull(i + 1)?.kind == TokKind.NUMBER && !tokens[i + 1].spaced
                ) {
                    text += "." + tokens[i + 1].text
                    i += 2
                } else {
                    break
                }
            }
            out.add(Tok(TokKind.NUMBER, text, t.spaced))
        }
        return out
    }

    /** Joins `1,000` and `1{,}000`. Inside brackets a plain comma separates arguments instead. */
    private fun joinThousands(tokens: List<Tok>): List<Tok> {
        val out = ArrayList<Tok>(tokens.size)
        var listDepth = 0
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when (t.kind) {
                TokKind.LPAREN, TokKind.LBRACKET, TokKind.LSET -> listDepth++
                TokKind.RPAREN, TokKind.RBRACKET, TokKind.RSET -> listDepth--
                else -> {}
            }
            i++
            val isSubscript = out.lastOrNull()?.kind == TokKind.UNDERSCORE ||
                (out.lastOrNull()?.kind == TokKind.LBRACE && out.getOrNull(out.size - 2)?.kind == TokKind.UNDERSCORE)
            if (t.kind != TokKind.NUMBER || t.text.length > 3 || isSubscript) {
                out.add(t)
                continue
            }
            var text = t.text
            while ('.' !in text) {
                val braced = tokens.getOrNull(i)?.kind == TokKind.LBRACE &&
                    tokens.getOrNull(i + 1)?.kind == TokKind.COMMA && tokens.getOrNull(i + 2)?.kind == TokKind.RBRACE
                val plain = listDepth == 0 && tokens.getOrNull(i)?.kind == TokKind.COMMA
                if (!braced && !plain) break
                val groupIdx = if (braced) i + 3 else i + 1
                val group = tokens.getOrNull(groupIdx) ?: break
                if (group.kind != TokKind.NUMBER || group.spaced || group.text.substringBefore('.').length != 3) break
                text += group.text
                i = groupIdx + 1
            }
            out.add(t.copy(text = text))
        }
        return out
    }

    /** Resolves `\mathrm{d}`, `{\bf A}`, `\operatorname{rank}`, and `f^{\prime}`. */
    private fun normalizeFontsAndPrimes(tokens: List<Tok>): List<Tok> {
        val out = ArrayList<Tok>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            val next = tokens.getOrNull(i + 1)
            if (t.kind == TokKind.CARET && next?.kind == TokKind.PRIME) {
                i++
                continue
            }
            if (t.kind == TokKind.CARET && next?.kind == TokKind.LBRACE) {
                var j = i + 2
                while (tokens.getOrNull(j)?.kind == TokKind.PRIME) j++
                if (j > i + 2 && tokens.getOrNull(j)?.kind == TokKind.RBRACE) {
                    out.addAll(tokens.subList(i + 2, j))
                    i = j + 1
                    continue
                }
            }
            if (t.isFont() && next?.kind == TokKind.LBRACE) {
                val close = matchingBrace(tokens, i + 1)
                out.addAll(applyFont(t.text, normalizeFontsAndPrimes(tokens.subList(i + 2, close))))
                i = close + 1
                continue
            }
            // Old-style switch: `{\rm d}`
            if (t.kind == TokKind.LBRACE && next != null && next.isFont() && tokens.getOrNull(i + 2)?.kind != TokKind.LBRACE) {
                val close = matchingBrace(tokens, i)
                val inner = applyFont(next.text, normalizeFontsAndPrimes(tokens.subList(i + 2, close)))
                val prev = out.lastOrNull()?.kind
                val isArg = prev == TokKind.CARET || prev == TokKind.UNDERSCORE || prev == TokKind.CMD
                val only = inner.singleOrNull()
                if (!isArg && only != null && (only.kind == TokKind.CMD || only.text == "d")) {
                    out.add(only)
                } else {
                    out.add(t)
                    out.addAll(inner)
                    out.add(tokens[close])
                }
                i = close + 1
                continue
            }
            if (!t.isFont()) out.add(t)
            i++
        }
        return out
    }

    private fun Tok.isFont(): Boolean = kind == TokKind.CMD && text in FONT_CMDS

    private fun matchingBrace(tokens: List<Tok>, openIdx: Int): Int {
        var depth = 0
        for (i in openIdx until tokens.size) {
            if (tokens[i].kind == TokKind.LBRACE) depth++
            if (tokens[i].kind == TokKind.RBRACE && --depth == 0) return i
        }
        fail("Missing closing }")
    }

    private fun applyFont(font: String, inner: List<Tok>): List<Tok> {
        val first = inner.firstOrNull() ?: return emptyList()
        val isWord = first.kind != TokKind.NUMBER && inner.all {
            it.kind == TokKind.IDENT || it.kind == TokKind.NUMBER || (it.kind == TokKind.CMD && it.text in MATH_FUNC_MAP)
        }
        if (!isWord) return listOf(Tok(TokKind.LBRACE, "{")) + inner + Tok(TokKind.RBRACE, "}")
        if (inner.size == 2 && first.text == "d" && inner[1].kind == TokKind.IDENT) return inner // \mathrm{dx}
        val word = inner.joinToString("") { it.text }
        val isFunction = word in MATH_FUNC_MAP || (font == "operatorname" && word.length > 1)
        return listOf(Tok(if (isFunction) TokKind.CMD else TokKind.IDENT, word, first.spaced))
    }

    // -------------------------------------------------------------------------
    // Top-level Statement Parser
    // -------------------------------------------------------------------------

    /** [boundVars] are index, parameter and integration names; they win over constants such as `i`. */
    private data class ParseContext(
        val knownFunctions: Set<String>,
        val knownMatrices: Set<String>,
        val boundVars: Set<String> = emptySet(),
    ) {
        fun binding(names: Collection<String>): ParseContext = copy(boundVars = boundVars + names)
    }

    private data class ParsedStatement(
        val baseWoxi: String,
        val kind: CalcExpressionKind,
        val isMatrix: Boolean = false,
    )

    private fun parseStatement(tokens: List<Tok>, ctx: ParseContext): ParsedStatement {
        if (tokens.isEmpty()) return ParsedStatement("", CalcExpressionKind.EMPTY)
        // `2 + 3 =` asks for the value
        if (tokens.size > 1 && tokens.last().let { it.kind == TokKind.EQ && it.text == "=" }) {
            val body = tokens.dropLast(1)
            if (findTopLevelRelation(body) != null) fail("Incomplete expression after =")
            return parseStatement(body, ctx)
        }
        if (tokens.any { it.isPlusMinus() }) return parsePlusMinus(tokens, ctx)

        parseSystem(tokens, ctx)?.let { return it }

        val opIdx = findTopLevelRelation(tokens)
        if (opIdx != null) {
            val opTok = tokens[opIdx]
            val lhsToks = tokens.subList(0, opIdx)
            val rhsToks = tokens.subList(opIdx + 1, tokens.size)
            val isChain = findTopLevelRelation(rhsToks) != null
            val isAssign = opTok.text == "=" || opTok.kind == TokKind.COLON_EQ

            if (isAssign && !isChain) {
                // Case 1: Function definition f(x) = ... or g(x, y) = ...
                val fnDef = tryParseFunctionDefLhs(lhsToks, ctx)
                if (fnDef != null) {
                    val (fnName, params) = fnDef
                    val fnCtx = ctx.copy(knownFunctions = ctx.knownFunctions + fnName).binding(params)
                    val rhs = ExprParser(rhsToks, fnCtx).parseAll()
                    val paramPatterns = params.joinToString(", ") { "${it}_" }
                    return ParsedStatement("$fnName[$paramPatterns] := ${rhs.code}", CalcExpressionKind.FUNCTION_DEF)
                }

                // Case 2: Variable assignment a = 5 or x_{1} = 3/2 (single user symbol not referenced in RHS)
                val lhsTok = lhsToks.singleOrNull()
                if (lhsTok != null && (lhsTok.text == "e" || lhsTok.text == "i" || lhsTok.text == "pi")) {
                    fail("${lhsTok.text} is a constant and cannot be redefined")
                }
                val singleSym = tryParseSingleUserSymbol(lhsToks, ctx)
                if (singleSym != null) {
                    val rhs = ExprParser(rhsToks, ctx).parseAll()
                    val rhsSyms = CalcDependencyGraph.extractSymbols(rhs.code).referencedSymbols
                    if (singleSym !in rhsSyms) {
                        return ParsedStatement("$singleSym = ${rhs.code}", CalcExpressionKind.ASSIGNMENT, rhs.isMatrix)
                    }
                }
                if (opTok.kind == TokKind.COLON_EQ) fail("Unsupported definition")
            }

            // Case 3: Equation, inequality or chain such as 0 < x < 5
            return ParsedStatement(parseRelation(tokens, ctx), CalcExpressionKind.EQUATION)
        }

        val expr = ExprParser(tokens, ctx).parseAll()
        val kind = if (expr.isMatrix) CalcExpressionKind.MATRIX else classifyWoxi(expr.code)
        return ParsedStatement(expr.code, kind, expr.isMatrix)
    }

    private fun Tok.isPlusMinus(): Boolean = kind == TokKind.CMD && (text == "pm" || text == "mp")

    /** `x = \pm 2` stands for both signs: a list of values, or alternatives joined with `||` in an equation. */
    private fun parsePlusMinus(tokens: List<Tok>, ctx: ParseContext): ParsedStatement {
        val (upper, lower) = listOf("pm", "mp").map { plusCmd ->
            val signed = tokens.map {
                if (!it.isPlusMinus()) it
                else if (it.text == plusCmd) Tok(TokKind.PLUS, "+")
                else Tok(TokKind.MINUS, "-")
            }
            parseStatement(signed, ctx)
        }
        if (upper.isMatrix || upper.baseWoxi.startsWith("{") || upper.kind != lower.kind) fail("Unsupported use of ±")
        if (upper.kind == CalcExpressionKind.EQUATION) {
            return ParsedStatement("${upper.baseWoxi} || ${lower.baseWoxi}", CalcExpressionKind.EQUATION)
        }
        val op = CalcDependencyGraph.findTopLevelAssignmentOp(upper.baseWoxi)
        val rhsStart = if (op == null) 0 else op.first + op.second + 1
        val lhs = upper.baseWoxi.substring(0, rhsStart)
        return upper.copy(baseWoxi = "$lhs{${upper.baseWoxi.substring(rhsStart)}, ${lower.baseWoxi.substring(rhsStart)}}")
    }

    /** Equations separated by commas or written in cases/aligned/array rows -> `{eq1, eq2}`. */
    private fun parseSystem(tokens: List<Tok>, ctx: ParseContext): ParsedStatement? {
        val equations: List<List<Tok>>
        val env = parseWholeEnvironment(tokens)
        if (env != null) {
            val rows = env.rows.map { it.flatten() }
            if (rows.size == 1 && env.name in SYSTEM_ENVS && (env.rows[0].size == 1 || isSystem(env))) {
                return parseStatement(rows[0], ctx)
            }
            if (!isSystem(env)) return null
            equations = rows
        } else {
            equations = splitTopLevel(tokens, TokKind.COMMA)
            if (equations.size < 2) return null
            if (equations.any { findTopLevelRelation(it) == null }) fail("Unexpected ,")
            if (tryParseFunctionDefLhs(equations[0].takeWhile { !it.isRelation() }, ctx) != null) {
                fail("Conditions after a function definition are not supported")
            }
        }
        if (equations.any { findTopLevelRelation(it) == null }) fail("Every line of a system needs a relation")
        val code = equations.joinToString(", ") { parseRelation(it, ctx) }
        return ParsedStatement("{$code}", CalcExpressionKind.EQUATION)
    }

    private fun isSystem(env: Environment): Boolean = env.rows.any { row ->
        findTopLevelRelation(row[0]) != null && splitTopLevel(row[0], TokKind.COMMA).size == 1 ||
            row.any { it.firstOrNull()?.isRelation() == true }
    }

    private fun parseRelation(tokens: List<Tok>, ctx: ParseContext): String {
        val code = StringBuilder()
        var rest = tokens
        while (true) {
            val opIdx = findTopLevelRelation(rest)
            code.append(ExprParser(if (opIdx == null) rest else rest.subList(0, opIdx), ctx).parseAll().code)
            if (opIdx == null) return code.toString()
            val op = rest[opIdx]
            if (op.kind == TokKind.COLON_EQ) fail("Unexpected :=")
            code.append(' ').append(if (op.kind == TokKind.EQ) "==" else op.text).append(' ')
            rest = rest.subList(opIdx + 1, rest.size)
        }
    }

    private fun Tok.isRelation(): Boolean = when (kind) {
        TokKind.EQ, TokKind.COLON_EQ, TokKind.NEQ, TokKind.LEQ, TokKind.GEQ, TokKind.LT, TokKind.GT -> true
        else -> false
    }

    private fun findTopLevelRelation(tokens: List<Tok>): Int? = findTopLevel(tokens) { it.isRelation() }

    private fun findTopLevel(tokens: List<Tok>, predicate: (Tok) -> Boolean): Int? {
        var depth = 0
        for ((i, t) in tokens.withIndex()) {
            when {
                t.kind == TokKind.LPAREN || t.kind == TokKind.LBRACE || t.kind == TokKind.LBRACKET || t.kind == TokKind.LSET ||
                    (t.kind == TokKind.CMD && t.text == "begin") -> depth++
                t.kind == TokKind.RPAREN || t.kind == TokKind.RBRACE || t.kind == TokKind.RBRACKET || t.kind == TokKind.RSET ||
                    (t.kind == TokKind.CMD && t.text == "end") -> depth--
                depth == 0 && predicate(t) -> return i
            }
        }
        return null
    }

    private fun splitTopLevel(tokens: List<Tok>, separator: TokKind): List<List<Tok>> {
        val parts = ArrayList<List<Tok>>()
        var rest = tokens
        while (true) {
            val idx = findTopLevel(rest) { it.kind == separator } ?: break
            parts.add(rest.subList(0, idx))
            rest = rest.subList(idx + 1, rest.size)
        }
        parts.add(rest)
        return parts
    }

    /** OCR wraps whole cells in braces: `{ x + y = 3 }`. */
    private fun unwrapBraces(tokens: List<Tok>): List<Tok> {
        var toks = tokens
        while (toks.firstOrNull()?.kind == TokKind.LBRACE && matchingBrace(toks, 0) == toks.lastIndex) {
            toks = toks.subList(1, toks.lastIndex)
        }
        return toks
    }

    private data class Environment(val name: String, val rows: List<List<List<Tok>>>, val endIdx: Int)

    /** The environment that makes up all of [tokens], with an optional `\left\{` in front. */
    private fun parseWholeEnvironment(tokens: List<Tok>): Environment? {
        val start = if (tokens.firstOrNull()?.kind == TokKind.LSET) 1 else 0
        if (tokens.getOrNull(start)?.let { it.kind == TokKind.CMD && it.text == "begin" } != true) return null
        val env = readEnvironment(tokens, start + 1)
        return if (env.endIdx == tokens.size) env else null
    }

    /** Reads rows and cells, starting at the `{name}` after `\begin`. */
    private fun readEnvironment(tokens: List<Tok>, nameIdx: Int): Environment {
        fun groupEnd(openIdx: Int): Int {
            if (tokens.getOrNull(openIdx)?.kind != TokKind.LBRACE) fail("Incomplete environment")
            return matchingBrace(tokens, openIdx)
        }

        val nameEnd = groupEnd(nameIdx)
        val name = tokens.subList(nameIdx + 1, nameEnd).joinToString("") { it.text }
        var i = nameEnd + 1
        if (name == "array" || name == "alignedat") {
            if (tokens.getOrNull(i)?.kind == TokKind.LBRACKET) { // vertical position, e.g. [t]
                while (i < tokens.size && tokens[i].kind != TokKind.RBRACKET) i++
                i++
            }
            i = groupEnd(i) + 1 // column spec, e.g. {cc}
        }

        val rows = ArrayList<List<List<Tok>>>()
        var row = ArrayList<List<Tok>>()
        var cell = ArrayList<Tok>()
        var nested = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.kind == TokKind.CMD && t.text == "end" && nested == 0) {
                if (cell.isNotEmpty() || row.isNotEmpty()) {
                    row.add(unwrapBraces(cell))
                    rows.add(row)
                }
                if (rows.isEmpty()) fail("Empty $name")
                return Environment(name, rows, groupEnd(i + 1) + 1)
            }
            when {
                nested == 0 && t.kind == TokKind.AMP -> {
                    row.add(unwrapBraces(cell))
                    cell = ArrayList()
                }
                nested == 0 && t.kind == TokKind.DOUBLE_BACKSLASH -> {
                    row.add(unwrapBraces(cell))
                    rows.add(row)
                    row = ArrayList()
                    cell = ArrayList()
                }
                else -> {
                    if (t.kind == TokKind.CMD && t.text == "begin") nested++
                    if (t.kind == TokKind.CMD && t.text == "end") nested--
                    cell.add(t)
                }
            }
            i++
        }
        fail("Missing \\end{$name}")
    }

    private fun tryParseFunctionDefLhs(tokens: List<Tok>, ctx: ParseContext): Pair<String, List<String>>? {
        if (tokens.size < 4) return null
        val openIdx = tokens.indexOfFirst { it.kind == TokKind.LPAREN }
        if (openIdx <= 0 || tokens.last().kind != TokKind.RPAREN) return null

        val fnName = tryParseSingleUserSymbol(tokens.subList(0, openIdx), ctx) ?: return null
        val params = splitTopLevel(tokens.subList(openIdx + 1, tokens.size - 1), TokKind.COMMA).map { slice ->
            if (slice.singleOrNull()?.text == "i") "i" else tryParseSingleUserSymbol(slice, ctx) ?: return null
        }
        return fnName to params
    }

    private fun tryParseSingleUserSymbol(tokens: List<Tok>, ctx: ParseContext): String? {
        val parser = ExprParser(tokens, ctx)
        val name = parser.tryConsumePlainSymbol() ?: return null
        return if (parser.isAtEnd() && name != "e" && name != "i") name else null
    }

    /** Avoids names that Woxi reserves: `N` -> `nUpper`, `Area` -> `areaUpper`. `X1` is safe. */
    private fun variableName(raw: String): String {
        val isSafe = !raw[0].isUpperCase() || (raw !in PROTECTED_LETTERS && raw.drop(1).all { it.isDigit() })
        return if (isSafe) raw else raw[0].lowercaseChar() + raw.drop(1) + "Upper"
    }

    // -------------------------------------------------------------------------
    // Recursive-Descent Expression Parser
    // -------------------------------------------------------------------------

    private enum class Prec { ADD, MUL, UNARY, DOT, POW, ATOM }

    private data class Expr(val code: String, val prec: Prec, val isMatrix: Boolean = false)

    private class ExprParser(
        tokens: List<Tok>,
        private val ctx: ParseContext,
        private var insideIntegral: Boolean = false,
    ) {
        private val tokens: MutableList<Tok> = tokens.toMutableList()
        private var pos: Int = 0
        private var insidePipes: Boolean = false

        /** Variables of differentials found in a numerator, as in `\int \frac{x dx}{1 + x^2}`. */
        private var numeratorDifferentials: List<String> = emptyList()

        fun isAtEnd(): Boolean = peek().kind == TokKind.EOF

        private fun peek(offset: Int = 0): Tok = tokens.getOrNull(pos + offset) ?: EOF_TOK

        private fun peekCmd(name: String): Boolean = peek().kind == TokKind.CMD && peek().text == name

        private fun advance(): Tok {
            val t = peek()
            if (pos < tokens.size) pos++
            return t
        }

        private fun match(kind: TokKind): Boolean {
            if (peek().kind == kind) {
                advance()
                return true
            }
            return false
        }

        private fun expect(kind: TokKind, text: String) {
            if (!match(kind)) failUnexpected("Missing $text")
        }

        private fun failUnexpected(atEnd: String = "Incomplete expression"): Nothing {
            val t = peek()
            fail(
                when (t.kind) {
                    TokKind.EOF -> atEnd
                    TokKind.CMD -> "Unsupported: \\${t.text}"
                    else -> "Unexpected ${t.text}"
                },
            )
        }

        private fun parse(toks: List<Tok>, context: ParseContext = ctx): Expr = ExprParser(toks, context).parseAll()

        /** Parses every token; anything left over is an error, never silently dropped. */
        fun parseAll(): Expr {
            val expr = parseExpression()
            if (!isAtEnd()) failUnexpected()
            if (numeratorDifferentials.isNotEmpty()) fail("Unexpected position of the differential")
            return expr
        }

        /** A name such as `x`, `x_{1}`, `\alpha` or `\hat{x}`; null if there is none or it has a computed index. */
        fun tryConsumePlainSymbol(): String? {
            val base = tryConsumeSymbolBase() ?: return null
            if (peek().kind != TokKind.UNDERSCORE) return variableName(base)
            advance()
            return plainSubscript(consumeArgTokens())?.let { subscriptedName(base, it) }
        }

        private fun tryConsumeSymbolBase(): String? {
            val t = peek()
            return when {
                t.kind == TokKind.IDENT -> {
                    if (t.text in CONNECTIVE_WORDS) fail("Unsupported text: ${t.text}")
                    advance().text
                }
                t.kind == TokKind.CMD && t.text in GREEK_LETTERS -> GREEK_LETTERS.getValue(advance().text)
                t.kind == TokKind.CMD && t.text in ACCENT_SUFFIXES -> {
                    advance()
                    val inner = ExprParser(consumeArgTokens(), ctx)
                    val base = inner.tryConsumeSymbolBase()
                    if (base == null || !inner.isAtEnd()) fail("Unsupported: \\${t.text} over an expression")
                    base + ACCENT_SUFFIXES.getValue(t.text)
                }
                else -> null
            }
        }

        private fun subscriptedName(base: String, subscript: String): String {
            val name = base + subscript
            // x_i must not become the Greek letter xi
            return variableName(if (name in GREEK_LETTERS) "${base}Sub$subscript" else name)
        }

        /** Letters and digits only; a bound index or arithmetic (`a_{n+1}`) is not a plain name. */
        private fun plainSubscript(toks: List<Tok>): String? {
            if (toks.isEmpty()) fail("Empty subscript")
            return toks.map { t ->
                when {
                    t.kind == TokKind.NUMBER && '.' !in t.text -> t.text
                    t.kind == TokKind.IDENT && t.text !in ctx.boundVars -> t.text
                    t.kind == TokKind.CMD && t.text in GREEK_LETTERS && GREEK_LETTERS.getValue(t.text) !in ctx.boundVars ->
                        GREEK_LETTERS.getValue(t.text)
                    t.kind == TokKind.CMD && t.text in MATH_FUNC_MAP -> t.text // x_{max}
                    else -> return null
                }
            }.joinToString("")
        }

        private fun parseExpression(): Expr {
            var left = parseMultiplicative()
            while (peek().kind == TokKind.PLUS || peek().kind == TokKind.MINUS) {
                // `\int \frac{dx}{x} + 1`: the integral ends with the fraction that holds dx
                if (numeratorDifferentials.isNotEmpty()) break
                val op = advance().text
                val right = parseMultiplicative()
                if (numeratorDifferentials.isNotEmpty()) fail("Unexpected position of the differential")
                left = combineAdd(left, op, right)
            }
            return left
        }

        private fun parseMultiplicative(): Expr {
            var left = parseUnary()
            while (true) {
                val next = peek()
                left = when {
                    match(TokKind.STAR) -> combineMul(left, parseUnary())
                    match(TokKind.SLASH) -> combineDiv(left, parseUnary())
                    peekCmd("bmod") -> {
                        advance()
                        Expr("Mod[${left.code}, ${parseUnary().code}]", Prec.ATOM)
                    }
                    canStartImplicitFactor(next) -> {
                        if (next.kind == TokKind.NUMBER && tokens[pos - 1].kind.let { it == TokKind.NUMBER || it == TokKind.PERCENT }) {
                            fail("Missing operator before ${next.text}")
                        }
                        combineMul(left, parsePower())
                    }
                    else -> return left
                }
            }
        }

        private fun canStartImplicitFactor(t: Tok): Boolean = when (t.kind) {
            TokKind.NUMBER, TokKind.LPAREN, TokKind.LBRACE, TokKind.LBRACKET, TokKind.LSET -> true
            TokKind.IDENT -> !(insideIntegral && differentialAt(pos) != null)
            TokKind.PIPE, TokKind.DOUBLE_PIPE -> !insidePipes
            TokKind.CMD -> t.text != "rfloor" && t.text != "rceil"
            else -> false
        }

        private fun parseUnary(): Expr {
            if (match(TokKind.PLUS)) {
                return parseUnary()
            }
            if (match(TokKind.MINUS)) {
                val inner = parseUnary()
                val code = when (inner.prec) {
                    Prec.ADD, Prec.UNARY, Prec.DOT -> "-(${inner.code})"
                    else -> "-${inner.code}"
                }
                return Expr(code, Prec.UNARY, inner.isMatrix)
            }
            return parsePower()
        }

        private fun parsePower(): Expr {
            val base = parsePostfix()
            if (!match(TokKind.CARET)) return base

            val special = consumeSpecialExponent()
            if (special != null) {
                return when (special) {
                    "circ" -> combineMul(base, Expr("Degree", Prec.ATOM))
                    "T", "top", "intercal" -> {
                        if (!base.isMatrix && !isUpperSymbol(base.code)) {
                            if (special != "T") fail("Transpose needs a matrix")
                            return combinePow(base, Expr("T", Prec.ATOM))
                        }
                        Expr("Transpose[${stripOuterParens(base.code)}]", Prec.ATOM, isMatrix = true)
                    }
                    else -> {
                        if (!base.isMatrix && !isUpperSymbol(base.code)) fail("Unsupported exponent: $special")
                        Expr("ConjugateTranspose[${stripOuterParens(base.code)}]", Prec.ATOM, isMatrix = true)
                    }
                }
            }
            return combinePow(base, parseExponent())
        }

        /** Exponents that are notation, not powers: degrees, transpose, conjugate transpose. */
        private fun consumeSpecialExponent(): String? {
            val braced = peek().kind == TokKind.LBRACE
            val t = if (braced) peek(1) else peek()
            if (braced && peek(2).kind != TokKind.RBRACE) return null
            val isSpecial = (t.kind == TokKind.IDENT && t.text == "T" && "T" !in ctx.boundVars) || t.kind == TokKind.STAR ||
                (t.kind == TokKind.CMD && t.text in setOf("circ", "top", "intercal", "dagger"))
            if (!isSpecial) return null
            pos += if (braced) 3 else 1
            return t.text
        }

        /** Right-associative: x^2^3 is x^(2^3). */
        private fun parseExponent(): Expr {
            val exp = parseScriptAtom()
            return if (match(TokKind.CARET)) combinePow(exp, parseExponent()) else exp
        }

        private fun parsePostfix(): Expr {
            val expr = parsePrimary()
            var bangs = 0
            while (match(TokKind.BANG)) bangs++
            if (bangs > 0) {
                if (expr.isMatrix) fail("Factorial of a matrix is not supported")
                val inner = if (expr.prec < Prec.ATOM) "(${expr.code})" else expr.code
                return Expr(inner + "!".repeat(bangs), Prec.POW)
            }
            if (match(TokKind.PERCENT)) {
                return combineDiv(expr, Expr("100", Prec.ATOM))
            }
            return expr
        }

        private fun parseScriptAtom(): Expr {
            if (match(TokKind.MINUS)) return negate(parseScriptAtom())
            if (match(TokKind.PLUS)) return parseScriptAtom()
            return parseBracedOrSingleArg()
        }

        private fun negate(inner: Expr): Expr {
            if (inner.isMatrix) fail("Unsupported matrix exponent")
            return Expr(if (inner.prec < Prec.POW) "-(${inner.code})" else "-${inner.code}", Prec.UNARY)
        }

        private fun parsePrimary(): Expr {
            val t = peek()
            return when (t.kind) {
                TokKind.NUMBER -> {
                    advance()
                    Expr(t.text, Prec.ATOM)
                }
                TokKind.LPAREN -> parseDelimited(TokKind.RPAREN, ")")
                TokKind.LBRACKET -> parseDelimited(TokKind.RBRACKET, "]")
                TokKind.LBRACE -> parseBracedGroup()
                TokKind.LSET -> parseSetOrCases()
                TokKind.PIPE -> {
                    advance()
                    if (match(TokKind.PIPE)) {
                        val inner = parseInsidePipes()
                        expect(TokKind.PIPE, "|")
                        expect(TokKind.PIPE, "|")
                        Expr("Norm[${inner.code}]", Prec.ATOM)
                    } else {
                        val inner = parseInsidePipes()
                        expect(TokKind.PIPE, "|")
                        val head = if (inner.isMatrix) "Det" else "Abs"
                        Expr("$head[${stripOuterParens(inner.code)}]", Prec.ATOM)
                    }
                }
                TokKind.DOUBLE_PIPE -> {
                    advance()
                    val inner = parseInsidePipes()
                    expect(TokKind.DOUBLE_PIPE, "‖")
                    Expr("Norm[${inner.code}]", Prec.ATOM)
                }
                TokKind.IDENT -> parseIdentifierOrCall()
                TokKind.CMD -> parseCommand()
                else -> failUnexpected()
            }
        }

        private fun parseInsidePipes(): Expr = nested(pipes = true) { parseExpression() }

        /** Runs [block] inside a delimiter, where an outer `|` or `dx` cannot end the expression. */
        private fun <T> nested(pipes: Boolean = false, block: () -> T): T {
            val savedPipes = insidePipes
            val savedIntegral = insideIntegral
            insidePipes = pipes
            insideIntegral = false
            val result = block()
            insidePipes = savedPipes
            insideIntegral = savedIntegral
            return result
        }

        private fun parseDelimited(close: TokKind, closeText: String): Expr {
            advance()
            val inner = nested { parseExpression() }
            expect(close, closeText)
            return parenthesized(inner)
        }

        private fun parenthesized(inner: Expr): Expr =
            if (inner.prec == Prec.ATOM) inner else inner.copy(code = "(${inner.code})", prec = Prec.ATOM)

        private fun parseBracedGroup(): Expr {
            advance() // '{'
            val inner = nested { parseExpression() }
            expect(TokKind.RBRACE, "}")
            return inner
        }

        /** `\{ ... \}` is a cases block, a list with commas, or grouping braces around one expression. */
        private fun parseSetOrCases(): Expr {
            val isWholeStart = pos == 0
            advance()
            if (peekCmd("begin")) {
                val expr = parseCommand()
                match(TokKind.RSET)
                return expr
            }
            val items = nested { parseCommaSeparated() }
            expect(TokKind.RSET, "\\}")
            if (items.size == 1) return parenthesized(items[0])
            // Woxi would apply arithmetic to each element, which is not what a set means
            if (!isWholeStart || !isAtEnd()) fail("Arithmetic with sets is not supported")
            return Expr("{${joinArgs(items)}}", Prec.ATOM)
        }

        private fun parseCommaSeparated(): List<Expr> {
            val items = arrayListOf(parseExpression())
            while (match(TokKind.COMMA)) items.add(parseExpression())
            return items
        }

        private fun parseCallArgs(): List<Expr> {
            expect(TokKind.LPAREN, "(")
            val args = nested { parseCommaSeparated() }
            expect(TokKind.RPAREN, ")")
            return args
        }

        private fun parseIdentifierOrCall(): Expr {
            parseInlineDerivative()?.let { return it }
            if (insideIntegral && differentialAt(pos) != null) fail("Unexpected position of the differential")
            return parseSymbol()
        }

        private fun parseSymbol(): Expr {
            val base = tryConsumeSymbolBase() ?: failUnexpected()
            var name = variableName(base)
            if (match(TokKind.UNDERSCORE)) {
                val subToks = consumeArgTokens()
                val plain = plainSubscript(subToks)
                if (plain == null) {
                    val index = splitTopLevel(subToks, TokKind.COMMA).joinToString(", ") { parse(it).code }
                    return Expr("$name[$index]", Prec.ATOM)
                }
                name = subscriptedName(base, plain)
            }
            if (name !in ctx.boundVars) {
                if (name == "e") return Expr("E", Prec.ATOM)
                if (name == "i") return Expr("I", Prec.ATOM)
            }

            val isKnownFn = name in ctx.knownFunctions || (name in DEFAULT_USER_FUNCTION_NAMES && name !in ctx.boundVars)
            var primes = 0
            while (match(TokKind.PRIME)) primes++
            if (primes > 0) {
                if (peek().kind != TokKind.LPAREN) fail("A prime needs a function argument, as in f'(x)")
                return Expr("$name${"'".repeat(primes)}[${joinArgs(parseCallArgs())}]", Prec.ATOM)
            }
            if (isKnownFn && peek().kind == TokKind.CARET) {
                parseCallWithExponent(name)?.let { return it }
            }
            // x(x + 1) is a product, but g(x, y) can only be a call
            if (peek().kind == TokKind.LPAREN && (isKnownFn || parenHoldsComma())) {
                return Expr("$name[${joinArgs(parseCallArgs())}]", Prec.ATOM)
            }
            return Expr(name, Prec.ATOM, isMatrix = name in ctx.knownMatrices && name !in ctx.boundVars)
        }

        private fun parenHoldsComma(): Boolean {
            var depth = 0
            for (i in pos until tokens.size) {
                when (tokens[i].kind) {
                    TokKind.LPAREN, TokKind.LBRACE, TokKind.LBRACKET, TokKind.LSET -> depth++
                    TokKind.RPAREN, TokKind.RBRACE, TokKind.RBRACKET, TokKind.RSET -> if (--depth == 0) return false
                    TokKind.COMMA -> if (depth == 1) return true
                    else -> {}
                }
            }
            return false
        }

        /** `f^2(x)` -> `f[x]^2` and `f^{(2)}(x)` -> the second derivative. */
        private fun parseCallWithExponent(name: String): Expr? {
            val savePos = pos
            advance() // '^'
            val expToks = consumeArgTokens()
            if (peek().kind != TokKind.LPAREN) {
                pos = savePos
                return null
            }
            if (expToks.firstOrNull()?.kind == TokKind.LPAREN) {
                val order = parse(expToks).code
                return Expr("Derivative[$order][$name][${joinArgs(parseCallArgs())}]", Prec.ATOM)
            }
            val exp = parse(expToks)
            if (exp.code.startsWith("-")) fail("Inverse of a user function is not supported")
            return combinePow(Expr("$name[${joinArgs(parseCallArgs())}]", Prec.ATOM), exp)
        }

        private fun joinArgs(args: List<Expr>): String = args.joinToString(", ") { it.code }

        private fun parseCommand(): Expr {
            if (peek().text in GREEK_LETTERS || peek().text in ACCENT_SUFFIXES) {
                if (peek().text == "Gamma" && peek(1).kind == TokKind.LPAREN) {
                    advance()
                    return Expr("Gamma[${joinArgs(parseCallArgs())}]", Prec.ATOM)
                }
                return parseSymbol()
            }
            val cmd = advance().text
            return when (cmd) {
                in FRAC_CMDS -> parseFracOrDerivative()
                "sqrt" -> parseSqrt()
                "int" -> parseIntegral(1)
                "iint" -> parseIntegral(2)
                "iiint" -> parseIntegral(3)
                "sum" -> parseBigOp("Sum")
                "prod" -> parseBigOp("Product")
                "lim" -> parseLimit()
                "partial" -> parsePartial()
                "binom", "dbinom", "tbinom" -> {
                    splitUnbracedDigits()
                    val n = parseBracedOrSingleArg()
                    val k = parseBracedOrSingleArg()
                    Expr("Binomial[${n.code}, ${k.code}]", Prec.ATOM)
                }
                "begin" -> parseEnvironment()
                "pi" -> Expr("Pi", Prec.ATOM)
                "infty" -> Expr("Infinity", Prec.ATOM)
                "degree" -> Expr("Degree", Prec.ATOM)
                "lfloor" -> parseRounding("Floor", "rfloor")
                "lceil" -> parseRounding("Ceiling", "rceil")
                in MATH_FUNC_MAP -> parseMathFunction(cmd)
                else -> {
                    if (variableName(cmd) !in ctx.knownFunctions || peek().kind != TokKind.LPAREN) fail("Unsupported: \\$cmd")
                    Expr("${variableName(cmd)}[${joinArgs(parseCallArgs())}]", Prec.ATOM)
                }
            }
        }

        private fun parseRounding(head: String, close: String): Expr {
            val inner = nested { parseExpression() }
            if (!peekCmd(close)) failUnexpected("Missing \\$close")
            advance()
            return Expr("$head[${inner.code}]", Prec.ATOM)
        }

        private fun parseFracOrDerivative(): Expr {
            splitUnbracedDigits()
            var numToks = consumeArgTokens()
            val denToks = consumeArgTokens()

            val derivative = parseDerivativeSpec(numToks, denToks)
            if (derivative != null) return applyDerivative(derivative)

            if (insideIntegral) {
                val (rest, variables) = stripTrailingDifferentials(numToks)
                if (variables.isNotEmpty()) {
                    if (numeratorDifferentials.isNotEmpty()) fail("Unexpected position of the differential")
                    numeratorDifferentials = variables
                    numToks = rest
                }
            }
            val num = if (numToks.isEmpty() && numeratorDifferentials.isNotEmpty()) {
                Expr("1", Prec.ATOM)
            } else {
                ExprParser(numToks, ctx, insideIntegral).parseAll()
            }
            return combineDiv(num, parse(denToks))
        }

        private fun stripTrailingDifferentials(toks: List<Tok>): Pair<List<Tok>, List<String>> {
            val scanner = ExprParser(toks, ctx)
            for (start in toks.indices) {
                val variables = ArrayList<String>()
                var i = start
                while (i < toks.size) {
                    val (variable, end) = scanner.differentialAt(i) ?: break
                    variables.add(variable)
                    i = end
                }
                if (variables.isNotEmpty() && i == toks.size) return toks.subList(0, start) to variables
            }
            return toks to emptyList()
        }

        private data class DerivativeSpec(
            val inlineExprTokens: List<Tok>,
            /** Variable and order, e.g. (x, "2") for dx^2. */
            val variables: List<Pair<String, String>>,
            val isPartial: Boolean,
        )

        private fun parseDerivativeSpec(numToks: List<Tok>, denToks: List<Tok>): DerivativeSpec? {
            if (numToks.isEmpty() || denToks.size < 2) return null
            if (!isDifferentialToken(numToks[0]) || !isDifferentialToken(denToks[0])) return null

            // Denominator: d <var> (^n)?, repeated for mixed partial derivatives
            val den = ExprParser(denToks, ctx)
            val variables = ArrayList<Pair<String, String>>()
            while (!den.isAtEnd()) {
                if (!isDifferentialToken(den.advance())) return null
                val variable = den.tryConsumePlainSymbol() ?: return null
                variables.add(variable to if (den.match(TokKind.CARET)) den.parseScriptAtom().code else "1")
            }

            // Numerator: d (^n)? <expr>?
            val num = ExprParser(numToks, ctx)
            num.advance()
            val order = if (num.match(TokKind.CARET)) num.parseScriptAtom().code else "1"
            val denOrder = variables.singleOrNull()?.second ?: variables.sumOf {
                it.second.toIntOrNull() ?: fail("Unsupported derivative order")
            }.toString()
            if (order != denOrder) fail("The orders of the derivative do not match")
            return DerivativeSpec(num.tokens.drop(num.pos), variables, numToks[0].text == "partial")
        }

        private fun applyDerivative(spec: DerivativeSpec): Expr {
            val variables = spec.variables.joinToString(", ") { (v, n) -> if (n == "1") v else "{$v, $n}" }
            val variable = spec.variables[0].first
            val isOperator = spec.inlineExprTokens.isEmpty()
            val target = if (isOperator) parseMultiplicative() else parse(spec.inlineExprTokens)
            val code = stripOuterParens(target.code)
            if (isOperator && !code.all { it.isLetterOrDigit() }) {
                return Expr("D[$code, $variables]", Prec.ATOM, target.isMatrix)
            }

            // dy/dx: `y` hides its dependence on x, and D[y, x] would claim 0
            if (code in ctx.knownFunctions && spec.variables.size == 1) {
                return Expr("D[$code[$variable], $variables]", Prec.ATOM)
            }
            val dependsOnVariable = variable in CalcDependencyGraph.extractSymbols(code).referencedSymbols
            return Expr(
                when {
                    dependsOnVariable -> "D[$code, $variables]"
                    !spec.isPartial -> "Dt[$code, $variables]"
                    spec.variables.size == 1 -> "If[FreeQ[$code, $variable], Dt[$code, $variables], D[$code, $variables]]"
                    else -> fail("Unknown dependence of $code on $variable")
                },
                Prec.ATOM,
                target.isMatrix,
            )
        }

        /** `dy/dx` or `d/dx (...)` written on one line. */
        private fun parseInlineDerivative(): Expr? {
            if (!isDifferentialToken(peek())) return null
            if (peek(1).kind == TokKind.CARET && tokens.drop(pos).zipWithNext().any { (a, b) -> a.kind == TokKind.SLASH && b.text == "d" }) {
                fail("Write higher derivatives as a fraction")
            }
            val slash = if (peek(1).kind == TokKind.SLASH) pos + 1 else differentialAt(pos)?.second ?: return null
            if (tokens.getOrNull(slash)?.kind != TokKind.SLASH) return null
            val (_, end) = differentialAt(slash + 1) ?: return null
            val spec = parseDerivativeSpec(tokens.subList(pos, slash), tokens.subList(slash + 1, end)) ?: return null
            pos = end
            return applyDerivative(spec)
        }

        /** `\partial_x f`; the fraction form is handled by [parseFracOrDerivative]. */
        private fun parsePartial(): Expr {
            if (!match(TokKind.UNDERSCORE)) fail("Unsupported: \\partial")
            val sub = ExprParser(consumeArgTokens(), ctx)
            val variable = sub.tryConsumePlainSymbol()
            if (variable == null || !sub.isAtEnd()) fail("Unsupported: \\partial")
            return applyDerivative(DerivativeSpec(emptyList(), listOf(variable to "1"), isPartial = true))
        }

        private fun parseSqrt(): Expr {
            var rootDegree: Expr? = null
            if (match(TokKind.LBRACKET)) {
                rootDegree = nested { parseExpression() }
                expect(TokKind.RBRACKET, "]")
            }
            val radicand = parseBracedOrSingleArg()
            if (radicand.isMatrix) fail("Root of a matrix is not supported")
            return if (rootDegree == null || rootDegree.code == "2") {
                Expr("Sqrt[${radicand.code}]", Prec.ATOM)
            } else {
                Expr("Surd[${radicand.code}, ${rootDegree.code}]", Prec.ATOM)
            }
        }

        /** Each integral sign takes the first differential after its body, so nested integrals pair up inside out. */
        private fun parseIntegral(signs: Int): Expr {
            var lower: Expr? = null
            var upper: Expr? = null
            repeat(2) {
                if (lower == null && match(TokKind.UNDERSCORE)) {
                    lower = parseScriptAtom()
                } else if (upper == null && match(TokKind.CARET)) {
                    upper = parseScriptAtom()
                }
            }
            val lo = lower
            val hi = upper
            if ((lo == null) != (hi == null)) fail("An integral needs both limits or none")
            if (signs > 1 && lo != null) fail("Limits on a multiple integral sign are not supported")

            val outerIntegral = insideIntegral
            insideIntegral = true
            val integrand = when {
                signs > 1 -> parseIntegral(signs - 1)
                differentialAt(pos) != null -> Expr("1", Prec.ATOM)
                else -> parseExpression()
            }
            insideIntegral = outerIntegral

            val trailing = differentialAt(pos)
            val variable = if (trailing != null) {
                pos = trailing.second
                trailing.first
            } else {
                if (numeratorDifferentials.isEmpty()) {
                    if (!isAtEnd()) failUnexpected()
                    fail("Missing differential (dx) in the integral")
                }
                numeratorDifferentials.first().also { numeratorDifferentials = numeratorDifferentials.drop(1) }
            }
            if (!outerIntegral) {
                if (numeratorDifferentials.isNotEmpty() || differentialAt(pos) != null) {
                    fail("More differentials than integral signs")
                }
                if (EMPTY_INTEGRAND.matches(integrand.code) && trailing != null && canStartImplicitFactor(peek())) {
                    fail("Write the integrand before d$variable")
                }
            }

            val spec = if (lo != null && hi != null) "{$variable, ${lo.code}, ${hi.code}}" else variable
            return Expr("Integrate[${stripOuterParens(integrand.code)}, $spec]", Prec.ATOM, integrand.isMatrix)
        }

        /** Variable and end index of a differential such as `dx` at [startIdx]. */
        private fun differentialAt(startIdx: Int): Pair<String, Int>? {
            val t = tokens.getOrNull(startIdx) ?: return null
            if (t.kind != TokKind.IDENT || t.text != "d") return null
            val next = tokens.getOrNull(startIdx + 1) ?: return null
            if (next.kind != TokKind.IDENT && !(next.kind == TokKind.CMD && next.text in GREEK_LETTERS)) return null
            if (next.text == "e") return null
            val sub = ExprParser(tokens.subList(startIdx + 1, tokens.size), ctx)
            val variable = sub.tryConsumePlainSymbol() ?: return null
            return variable to startIdx + 1 + sub.pos
        }

        private fun parseBigOp(head: String): Expr {
            var lowerToks: List<Tok>? = null
            var upperToks: List<Tok>? = null
            repeat(2) {
                if (lowerToks == null && match(TokKind.UNDERSCORE)) {
                    lowerToks = consumeArgTokens()
                } else if (upperToks == null && match(TokKind.CARET)) {
                    upperToks = consumeArgTokens()
                }
            }
            val lToks = lowerToks.orEmpty()
            val uToks = upperToks.orEmpty()
            val eqIdx = lToks.indexOfFirst { it.kind == TokKind.EQ }
            if (eqIdx <= 0 || uToks.isEmpty()) fail("$head needs limits such as i=1 and n")
            val index = ExprParser(lToks.subList(0, eqIdx), ctx)
            val variable = index.tryConsumePlainSymbol()
            if (variable == null || !index.isAtEnd() || variable == "e") fail("Unsupported index in $head")
            val start = parse(lToks.subList(eqIdx + 1, lToks.size)).code
            val end = parse(uToks).code
            val body = parseBody(variable)
            return Expr("$head[${stripOuterParens(body.code)}, {$variable, $start, $end}]", Prec.ATOM, body.isMatrix)
        }

        /** Parses the following term in this token stream, with [variable] bound. */
        private fun parseBody(variable: String): Expr {
            val body = ExprParser(tokens.subList(pos, tokens.size), ctx.binding(listOf(variable)), insideIntegral)
            body.insidePipes = insidePipes
            val expr = body.parseMultiplicative()
            pos += body.pos + (tokens.size - pos - body.tokens.size)
            numeratorDifferentials = numeratorDifferentials + body.numeratorDifferentials
            return expr
        }

        private fun parseLimit(): Expr {
            val subToks = if (match(TokKind.UNDERSCORE)) consumeArgTokens() else emptyList()
            val arrowIdx = subToks.indexOfFirst {
                it.kind == TokKind.CMD && (it.text == "to" || it.text == "rightarrow" || it.text == "longrightarrow")
            }
            if (arrowIdx <= 0) fail("A limit needs a target such as x \\to 0")
            val variableParser = ExprParser(subToks.subList(0, arrowIdx), ctx)
            val variable = variableParser.tryConsumePlainSymbol()
            if (variable == null || !variableParser.isAtEnd()) fail("Unsupported limit variable")
            var targetToks = subToks.subList(arrowIdx + 1, subToks.size)

            // Detect one-sided limit direction: 0^+ or 0^{+} or 0^- or 0^{-}
            var direction: String? = null
            val caretIdx = targetToks.indexOfLast { it.kind == TokKind.CARET }
            if (caretIdx > 0) {
                val sup = targetToks.subList(caretIdx + 1, targetToks.size)
                    .filter { it.kind != TokKind.LBRACE && it.kind != TokKind.RBRACE }
                if (sup.size == 1 && sup[0].kind == TokKind.PLUS) {
                    direction = "FromAbove"
                    targetToks = targetToks.subList(0, caretIdx)
                } else if (sup.size == 1 && sup[0].kind == TokKind.MINUS) {
                    direction = "FromBelow"
                    targetToks = targetToks.subList(0, caretIdx)
                }
            }

            val target = parse(targetToks).code
            val body = parseBody(variable)
            val directionArg = if (direction != null) ", Direction -> \"$direction\"" else ""
            return Expr("Limit[${stripOuterParens(body.code)}, $variable -> $target$directionArg]", Prec.ATOM, body.isMatrix)
        }

        private fun parseMathFunction(cmd: String): Expr {
            var baseArg: Expr? = null
            var powerExp: Expr? = null

            repeat(2) {
                if (baseArg == null && match(TokKind.UNDERSCORE)) {
                    baseArg = parseScriptAtom()
                } else if (powerExp == null && match(TokKind.CARET)) {
                    powerExp = parseScriptAtom()
                }
            }
            val base = baseArg
            val pow = powerExp
            if (base != null && cmd != "log") fail("Unsupported subscript on \\$cmd")

            // \sin^{-1}(x) is the inverse function, not 1/sin(x)
            val isInverse = pow?.code == "-1" && cmd in INVERSE_FUNC_MAP
            val head = if (isInverse) INVERSE_FUNC_MAP.getValue(cmd) else MATH_FUNC_MAP.getValue(cmd)

            val args: List<Expr> = when {
                peek().kind == TokKind.LPAREN -> parseCallArgs()
                peek().kind == TokKind.LSET && head in MULTI_ARG_HEADS -> {
                    advance()
                    val items = nested { parseCommaSeparated() }
                    expect(TokKind.RSET, "\\}")
                    items
                }
                else -> listOf(parseTightFunctionArg())
            }
            if (args.size > 1 && head !in MULTI_ARG_HEADS) fail("\\$cmd takes one argument")

            if (args.any { it.isMatrix } && head !in MATRIX_ARG_HEADS) {
                if (head != "Exp" || pow != null) fail("\\$cmd of a matrix is not supported")
                return Expr("MatrixExp[${args[0].code}]", Prec.ATOM, isMatrix = true)
            }

            // \log without a base is the common logarithm; the natural one is \ln
            val logBase = if (cmd == "log" || cmd == "lg") "${base?.code ?: "10"}, " else ""
            val call = Expr("$head[$logBase${joinArgs(args)}]", Prec.ATOM)
            return if (pow != null && !isInverse) combinePow(call, pow) else call
        }

        /**
         * Argument of a bare `\sin 2x`, `\cos \frac{\pi}{2}` or `\sin x^2`. It ends at an explicit operator, at the
         * next function, and, once it contains a variable, at a bracket, fraction, root or exponential.
         */
        private fun parseTightFunctionArg(): Expr {
            val startsWithBrace = peek().kind == TokKind.LBRACE
            var left = parseUnary()
            if (startsWithBrace && left.prec == Prec.ADD) return left
            while (true) {
                val next = peek()
                val isCoefficient = left.code.replace("Pi", "").none { it.isLetter() || it == '(' }
                val continues = when (next.kind) {
                    TokKind.IDENT -> canStartImplicitFactor(next) && (isCoefficient || next.text != "e")
                    TokKind.LPAREN -> isCoefficient
                    TokKind.CMD -> next.text in GREEK_LETTERS || next.text == "pi" ||
                        (isCoefficient && (next.text in FRAC_CMDS || next.text == "sqrt"))
                    else -> false
                }
                if (!continues) return left
                left = combineMul(left, parsePower())
            }
        }

        private fun parseEnvironment(): Expr {
            val env = readEnvironment(tokens, pos)
            val isCases = env.name in SYSTEM_ENVS || tokens.getOrNull(pos - 2)?.kind == TokKind.LSET
            pos = env.endIdx
            if (isCases) return parsePiecewise(env)
            if (env.name !in MATRIX_ENVS) fail("Unsupported environment: ${env.name}")
            if (env.rows.any { it.size != env.rows[0].size }) fail("Matrix rows have different lengths")

            val rows = env.rows.joinToString(", ") { row ->
                "{${row.joinToString(", ") { cell -> if (cell.isEmpty()) fail("Empty matrix entry") else parse(cell).code }}}"
            }
            return when (env.name) {
                "vmatrix" -> Expr("Det[{$rows}]", Prec.ATOM)
                "Vmatrix" -> Expr("Norm[{$rows}]", Prec.ATOM)
                else -> Expr("{$rows}", Prec.ATOM, isMatrix = true)
            }
        }

        private fun parsePiecewise(env: Environment): Expr {
            val pieces = env.rows.joinToString(", ") { row ->
                val cells = if (row.size == 1) splitTopLevel(row[0], TokKind.COMMA) else row
                if (cells.size != 2) fail("Each case needs a value and a condition")
                val value = if (cells[0].lastOrNull()?.kind == TokKind.COMMA) cells[0].dropLast(1) else cells[0]
                "{${parse(value).code}, ${parseCondition(cells[1])}}"
            }
            return Expr("Piecewise[{$pieces}]", Prec.ATOM)
        }

        private fun parseCondition(toks: List<Tok>): String {
            val word = toks.firstOrNull()?.takeIf { it.kind == TokKind.IDENT }?.text
            if (toks.size == 1 && (word == "otherwise" || word == "else")) return "True"
            val condition = if (word == "if" || word == "for" || word == "when") toks.drop(1) else toks
            if (findTopLevelRelation(condition) == null) fail("Each case needs a value and a condition")
            return parseRelation(condition, ctx)
        }

        private fun parseBracedOrSingleArg(): Expr {
            if (peek().kind == TokKind.LBRACE) return parseBracedGroup()
            requireSingleDigit()
            return if (peek().kind == TokKind.IDENT) parse(listOf(advance())) else parsePrimary()
        }

        private fun consumeArgTokens(): List<Tok> {
            if (peek().kind == TokKind.LBRACE) {
                val close = matchingBrace(tokens, pos)
                val result = tokens.subList(pos + 1, close).toList()
                pos = close + 1
                return result
            }
            requireSingleDigit()
            val t = peek()
            val isAtom = t.kind == TokKind.NUMBER || t.kind == TokKind.IDENT ||
                (t.kind == TokKind.CMD && (t.text in GREEK_LETTERS || t.text == "pi" || t.text == "infty"))
            if (!isAtom) failUnexpected()
            return listOf(advance())
        }

        /** LaTeX reads `x^23` as x^2 * 3, but the writer may have meant x^{23}. */
        private fun requireSingleDigit() {
            val t = peek()
            if (t.kind == TokKind.NUMBER && t.text.length > 1) fail("Ambiguous number ${t.text}: use braces")
        }

        /** `\frac12` is \frac{1}{2}. */
        private fun splitUnbracedDigits() {
            val t = peek()
            if (t.kind == TokKind.NUMBER && t.text.length == 2 && peek(1).kind != TokKind.LBRACE) {
                tokens[pos] = t.copy(text = t.text.take(1))
                tokens.add(pos + 1, t.copy(text = t.text.drop(1)))
            }
        }

        private fun combineAdd(left: Expr, op: String, right: Expr): Expr {
            var l = left
            var r = right
            if (l.isMatrix != r.isMatrix) {
                if (l.isMatrix) r = asMatrixTerm(r, l) else l = asMatrixTerm(l, r)
            }
            val rhsCode = if (r.prec == Prec.ADD) "(${r.code})" else r.code
            return Expr("${l.code} $op $rhsCode", Prec.ADD, l.isMatrix || r.isMatrix)
        }

        /** Resolves `I` in `A - \lambda I`. Adding a plain scalar would silently apply to every element. */
        private fun asMatrixTerm(term: Expr, matrix: Expr): Expr = when {
            IDENTITY_SYMBOL.containsMatchIn(term.code) -> withIdentity(term, matrix)
            UPPER_SYMBOL.containsMatchIn(term.code) -> term // may be a matrix defined elsewhere
            else -> fail("Cannot add a matrix and a scalar")
        }

        private fun withIdentity(term: Expr, matrix: Expr): Expr =
            term.copy(code = term.code.replace(IDENTITY_SYMBOL, "IdentityMatrix[Length[${stripOuterParens(matrix.code)}]]"))

        private fun combineMul(left: Expr, right: Expr): Expr {
            if (left.isMatrix && right.isMatrix) return combineDot(left, right)
            if (left.isMatrix && UPPER_SYMBOL.containsMatchIn(right.code)) return combineDot(left, withIdentity(right, left))
            if (right.isMatrix && UPPER_SYMBOL.containsMatchIn(left.code)) return combineDot(withIdentity(left, right), right)
            val l = if (left.prec == Prec.ADD || left.prec == Prec.DOT) "(${left.code})" else left.code
            val r = if (right.prec == Prec.ADD || right.prec == Prec.UNARY || right.prec == Prec.DOT) "(${right.code})" else right.code
            return Expr("$l*$r", Prec.MUL, left.isMatrix || right.isMatrix)
        }

        private fun combineDot(left: Expr, right: Expr): Expr {
            val l = if (left.prec < Prec.DOT) "(${left.code})" else left.code
            val r = if (right.prec <= Prec.DOT) "(${right.code})" else right.code
            return Expr("$l . $r", Prec.DOT, isMatrix = true)
        }

        private fun combineDiv(num: Expr, den: Expr): Expr {
            if (den.isMatrix) fail("Cannot divide by a matrix")
            val n = if (num.prec == Prec.ADD || num.prec == Prec.DOT) "(${num.code})" else num.code
            val d = if (den.prec <= Prec.UNARY) "(${den.code})" else den.code
            return Expr("$n/$d", Prec.MUL, num.isMatrix)
        }

        private fun combinePow(base: Expr, exp: Expr): Expr {
            if (exp.isMatrix) {
                if (base.code != "E") fail("Unsupported matrix exponent")
                return Expr("MatrixExp[${exp.code}]", Prec.ATOM, isMatrix = true)
            }
            if (base.isMatrix) {
                val matrix = stripOuterParens(base.code)
                val code = if (exp.code == "-1") "Inverse[$matrix]" else "MatrixPower[$matrix, ${exp.code}]"
                return Expr(code, Prec.ATOM, isMatrix = true)
            }
            val baseCode = if (base.prec < Prec.ATOM) "(${base.code})" else base.code
            val expCode = if (exp.prec < Prec.ATOM) "(${exp.code})" else exp.code
            return Expr("$baseCode^$expCode", Prec.POW)
        }

        private fun isUpperSymbol(code: String): Boolean =
            UPPER_SYMBOL.matchEntire(code) != null

        private fun stripOuterParens(code: String): String {
            var s = code
            while (s.length >= 2 && s.first() == '(' && s.last() == ')') {
                var depth = 0
                var wrapsWhole = true
                for (i in 0 until s.lastIndex) {
                    when (s[i]) {
                        '(', '[', '{' -> depth++
                        ')', ']', '}' -> depth--
                    }
                    if (depth == 0) {
                        wrapsWhole = false
                        break
                    }
                }
                if (!wrapsWhole) break
                s = s.substring(1, s.lastIndex)
            }
            return s
        }

        private fun isDifferentialToken(t: Tok): Boolean =
            (t.kind == TokKind.IDENT && t.text == "d") ||
                (t.kind == TokKind.CMD && t.text == "partial")
    }

    private val PREFERRED_VARS = listOf("x", "t", "y", "z", "u", "n", "k")

    private val CALCULUS_PREFIXES = listOf("Integrate[", "D[", "Dt[", "Sum[", "Product[", "Limit[")

    private val FRAC_CMDS = setOf("frac", "dfrac", "tfrac")

    private val DIGIT_ARG_CMDS = FRAC_CMDS + setOf("binom", "dbinom", "tbinom", "sqrt")

    private val FONT_CMDS = setOf(
        "mathrm", "text", "textrm", "textit", "textbf", "textup", "mbox", "mathbf", "mathit", "mathsf", "mathcal",
        "mathnormal", "boldsymbol", "bm", "operatorname", "rm", "bf", "it", "cal",
    )

    /** Accents that make a new variable, e.g. `\hat{x}` -> `xHat`. */
    private val ACCENT_SUFFIXES = mapOf(
        "hat" to "Hat", "widehat" to "Hat",
        "bar" to "Bar", "overline" to "Bar",
        "vec" to "Vec", "overrightarrow" to "Vec",
        "tilde" to "Tilde", "widetilde" to "Tilde",
        "dot" to "Dot", "ddot" to "Ddot",
    )

    /** Words that connect statements. They must never become variables. */
    private val CONNECTIVE_WORDS = setOf("if", "for", "when", "and", "or", "where", "otherwise", "else", "with")

    private val SYSTEM_ENVS = setOf(
        "cases", "dcases", "rcases", "aligned", "align", "align*", "alignedat", "split", "gathered", "gather", "eqnarray",
    )

    private val MATRIX_ENVS = setOf(
        "matrix", "pmatrix", "bmatrix", "Bmatrix", "vmatrix", "Vmatrix", "smallmatrix", "array",
    )

    private val MATRIX_HEADS = setOf(
        "Inverse", "Transpose", "ConjugateTranspose", "MatrixPower", "MatrixExp", "IdentityMatrix",
    )

    /** Functions that take a matrix as a whole; the others would silently apply to each element. */
    private val MATRIX_ARG_HEADS = setOf("Det", "Tr", "MatrixRank", "Max", "Min")

    private val MULTI_ARG_HEADS = setOf("Max", "Min", "GCD", "LCM")

    /** Single letters that Woxi reserves; as variables they become e.g. `nUpper`. */
    private val PROTECTED_LETTERS = setOf("C", "D", "E", "I", "N")

    private val UPPER_SYMBOL = Regex("""\b(?![EI]\b)(?:[A-Z][0-9]*|[a-z]Upper)\b(?!\[)""")

    private val EMPTY_INTEGRAND = Regex("""(?:Integrate\[)*1(?:, .*)?""")

    private val IDENTITY_SYMBOL = Regex("""\biUpper\b""")

    private val DEFAULT_USER_FUNCTION_NAMES = setOf("f", "g", "h", "F", "G", "H")

    private val BUILTIN_CONSTANTS_SET = setOf("Pi", "E", "I", "Infinity", "e")

    private val ASCII_MATH_KEYWORDS = listOf(
        "arcsinh", "arccosh", "arctanh", "arcsin", "arccos", "arctan",
        "sinh", "cosh", "tanh", "coth", "sech", "csch",
        "sqrt", "sin", "cos", "tan", "cot", "sec", "csc",
        "exp", "log", "ln", "det", "abs", "lim", "gcd", "lcm", "max", "min",
    )

    private val MATH_FUNC_MAP: Map<String, String> = mapOf(
        "sin" to "Sin",
        "cos" to "Cos",
        "tan" to "Tan",
        "cot" to "Cot",
        "sec" to "Sec",
        "csc" to "Csc",
        "arcsin" to "ArcSin",
        "arccos" to "ArcCos",
        "arctan" to "ArcTan",
        "sinh" to "Sinh",
        "cosh" to "Cosh",
        "tanh" to "Tanh",
        "coth" to "Coth",
        "sech" to "Sech",
        "csch" to "Csch",
        "ln" to "Log",
        "log" to "Log",
        "exp" to "Exp",
        "det" to "Det",
        "lg" to "Log",
        "tr" to "Tr",
        "trace" to "Tr",
        "rank" to "MatrixRank",
        "arccot" to "ArcCot",
        "arcsec" to "ArcSec",
        "arccsc" to "ArcCsc",
        "arcsinh" to "ArcSinh",
        "arccosh" to "ArcCosh",
        "arctanh" to "ArcTanh",
        "arsinh" to "ArcSinh",
        "arcosh" to "ArcCosh",
        "artanh" to "ArcTanh",
        "sgn" to "Sign",
        "sign" to "Sign",
        "erf" to "Erf",
        "arg" to "Arg",
        "Re" to "Re",
        "Im" to "Im",
        "abs" to "Abs",
        "gcd" to "GCD",
        "lcm" to "LCM",
        "max" to "Max",
        "min" to "Min",
    )

    private val INVERSE_FUNC_MAP: Map<String, String> = mapOf(
        "sin" to "ArcSin",
        "cos" to "ArcCos",
        "tan" to "ArcTan",
        "cot" to "ArcCot",
        "sec" to "ArcSec",
        "csc" to "ArcCsc",
        "sinh" to "ArcSinh",
        "cosh" to "ArcCosh",
        "tanh" to "ArcTanh",
        "coth" to "ArcCoth",
        "sech" to "ArcSech",
        "csch" to "ArcCsch",
    )

    private val GREEK_LETTERS: Map<String, String> = mapOf(
        "alpha" to "alpha",
        "beta" to "beta",
        "gamma" to "gamma",
        "delta" to "delta",
        "epsilon" to "epsilon",
        "varepsilon" to "epsilon",
        "zeta" to "zeta",
        "eta" to "eta",
        "theta" to "theta",
        "vartheta" to "theta",
        "iota" to "iota",
        "kappa" to "kappa",
        "lambda" to "lambda",
        "mu" to "mu",
        "nu" to "nu",
        "xi" to "xi",
        "rho" to "rho",
        "varrho" to "rho",
        "sigma" to "sigma",
        "varsigma" to "sigma",
        "tau" to "tau",
        "upsilon" to "upsilon",
        "phi" to "phi",
        "varphi" to "phi",
        "chi" to "chi",
        "psi" to "psi",
        "omega" to "omega",
        "Delta" to "deltaUpper",
        "Gamma" to "gammaUpper",
        "Lambda" to "lambdaUpper",
        "Omega" to "omegaUpper",
        "Phi" to "phiUpper",
        "Psi" to "psiUpper",
        "Sigma" to "sigmaUpper",
        "Theta" to "thetaUpper",
        "Xi" to "xiUpper",
        "Pi" to "piUpper",
        "Upsilon" to "upsilonUpper",
        "ell" to "ell",
        "hbar" to "hbar",
    )
}
