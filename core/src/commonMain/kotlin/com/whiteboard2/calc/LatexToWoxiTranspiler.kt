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
)

object LatexToWoxiTranspiler {

    fun transpile(
        latex: String,
        modifier: CalcModifier = CalcModifier.AUTO,
        knownFunctions: Set<String> = emptySet(),
    ): String = analyze(latex, modifier, knownFunctions).woxiInput

    fun analyze(
        latex: String,
        modifier: CalcModifier = CalcModifier.AUTO,
        knownFunctions: Set<String> = emptySet(),
    ): TranspileResult {
        val cleaned = stripMathDelimiters(latex)
        if (cleaned.isBlank()) {
            return TranspileResult(
                baseWoxi = "",
                woxiInput = "",
                kind = CalcExpressionKind.EMPTY,
                suggestedActions = emptyList(),
                definedSymbols = emptyList(),
                referencedSymbols = emptyList(),
            )
        }
        val tokens = tokenize(cleaned)
        val parsed = parseStatement(tokens, knownFunctions)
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
        if (hasTopLevelEquality(trimmed)) return CalcExpressionKind.EQUATION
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
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        PIPE,
        PLUS,
        MINUS,
        STAR,
        SLASH,
        CARET,
        UNDERSCORE,
        BANG,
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

    private data class Tok(val kind: TokKind, val text: String)

    private fun tokenize(input: String): List<Tok> {
        val out = ArrayList<Tok>()
        var i = 0
        val n = input.length

        while (i < n) {
            val c = input[i]
            if (c.isWhitespace() || c == '~') {
                i++
                continue
            }
            if (c == '\\') {
                if (i + 1 < n && input[i + 1] == '\\') {
                    out.add(Tok(TokKind.DOUBLE_BACKSLASH, "\\\\"))
                    i += 2
                    continue
                }
                if (i + 1 < n && !input[i + 1].isLetter()) {
                    val next = input[i + 1]
                    i += 2
                    when (next) {
                        ',', ';', ':', '!', ' ', '>' -> {} // spacing commands
                        '{' -> out.add(Tok(TokKind.LBRACE, "{"))
                        '}' -> out.add(Tok(TokKind.RBRACE, "}"))
                        '|' -> out.add(Tok(TokKind.PIPE, "|"))
                        else -> {}
                    }
                    continue
                }
                val start = i + 1
                var j = start
                while (j < n && input[j].isLetter()) j++
                val cmd = input.substring(start, j)
                i = j
                when (cmd) {
                    "left", "right", "big", "Big", "bigg", "Bigg",
                    "bigl", "bigr", "Bigl", "Bigr", "biggl", "biggr",
                    "displaystyle", "textstyle", "scriptstyle", "limits", "nolimits",
                    "quad", "qquad", "enspace", "thinspace", "space", "!" -> {}
                    "lvert", "rvert", "vert" -> out.add(Tok(TokKind.PIPE, "|"))
                    "neq", "ne" -> out.add(Tok(TokKind.NEQ, "!="))
                    "le", "leq" -> out.add(Tok(TokKind.LEQ, "<="))
                    "ge", "geq" -> out.add(Tok(TokKind.GEQ, ">="))
                    "cdot", "times", "ast" -> out.add(Tok(TokKind.STAR, "*"))
                    "div" -> out.add(Tok(TokKind.SLASH, "/"))
                    else -> out.add(Tok(TokKind.CMD, cmd))
                }
                continue
            }
            if (c.isDigit() || (c == '.' && i + 1 < n && input[i + 1].isDigit())) {
                val start = i
                while (i < n && input[i].isDigit()) i++
                if (i < n && input[i] == '.' && i + 1 < n && input[i + 1].isDigit()) {
                    i++
                    while (i < n && input[i].isDigit()) i++
                }
                out.add(Tok(TokKind.NUMBER, input.substring(start, i)))
                continue
            }
            if (c.isLetter()) {
                val matchedKeyword = matchAsciiMathKeyword(input, i)
                if (matchedKeyword != null) {
                    out.add(Tok(TokKind.CMD, matchedKeyword))
                    i += matchedKeyword.length
                } else {
                    out.add(Tok(TokKind.IDENT, c.toString()))
                    i++
                }
                continue
            }
            when (c) {
                '{' -> out.add(Tok(TokKind.LBRACE, "{"))
                '}' -> out.add(Tok(TokKind.RBRACE, "}"))
                '(' -> out.add(Tok(TokKind.LPAREN, "("))
                ')' -> out.add(Tok(TokKind.RPAREN, ")"))
                '[' -> out.add(Tok(TokKind.LBRACKET, "["))
                ']' -> out.add(Tok(TokKind.RBRACKET, "]"))
                '|' -> out.add(Tok(TokKind.PIPE, "|"))
                '+' -> out.add(Tok(TokKind.PLUS, "+"))
                '-' -> out.add(Tok(TokKind.MINUS, "-"))
                '*' -> out.add(Tok(TokKind.STAR, "*"))
                '/' -> out.add(Tok(TokKind.SLASH, "/"))
                '^' -> out.add(Tok(TokKind.CARET, "^"))
                '_' -> out.add(Tok(TokKind.UNDERSCORE, "_"))
                '!' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        out.add(Tok(TokKind.NEQ, "!="))
                        i += 2
                        continue
                    }
                    out.add(Tok(TokKind.BANG, "!"))
                }
                ',' -> out.add(Tok(TokKind.COMMA, ","))
                '&' -> out.add(Tok(TokKind.AMP, "&"))
                ':' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        out.add(Tok(TokKind.COLON_EQ, ":="))
                        i += 2
                        continue
                    }
                }
                '=' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        out.add(Tok(TokKind.EQ, "=="))
                        i += 2
                        continue
                    }
                    out.add(Tok(TokKind.EQ, "="))
                }
                '<' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        out.add(Tok(TokKind.LEQ, "<="))
                        i += 2
                        continue
                    }
                    out.add(Tok(TokKind.LT, "<"))
                }
                '>' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        out.add(Tok(TokKind.GEQ, ">="))
                        i += 2
                        continue
                    }
                    out.add(Tok(TokKind.GT, ">"))
                }
            }
            i++
        }
        out.add(Tok(TokKind.EOF, ""))
        return out
    }

    private fun matchAsciiMathKeyword(input: String, pos: Int): String? {
        for (kw in ASCII_MATH_KEYWORDS) {
            if (!input.regionMatches(pos, kw, 0, kw.length)) continue
            val afterIdx = pos + kw.length
            if (afterIdx >= input.length) return kw
            val next = input[afterIdx]
            if (next == '(' || next == '^' || next == '_' || next == '{' || next.isWhitespace() || next == '\\') {
                return kw
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Top-level Statement Parser
    // -------------------------------------------------------------------------

    private data class ParsedStatement(
        val baseWoxi: String,
        val kind: CalcExpressionKind,
    )

    private fun parseStatement(
        tokens: List<Tok>,
        knownFunctions: Set<String>,
    ): ParsedStatement {
        val bodyTokens = tokens.dropLast(1) // drop EOF
        if (bodyTokens.isEmpty()) return ParsedStatement("", CalcExpressionKind.EMPTY)

        // Check for top-level relational/assignment operator
        val topOpIdx = findTopLevelRelationOrAssign(bodyTokens)
        if (topOpIdx != null) {
            val opTok = bodyTokens[topOpIdx]
            val lhsToks = bodyTokens.subList(0, topOpIdx)
            val rhsToks = bodyTokens.subList(topOpIdx + 1, bodyTokens.size)

            if (opTok.kind == TokKind.EQ && opTok.text == "=" || opTok.kind == TokKind.COLON_EQ) {
                // Case 1: Function definition f(x) = ... or g(x, y) = ...
                val fnDef = tryParseFunctionDefLhs(lhsToks)
                if (fnDef != null) {
                    val (fnName, params) = fnDef
                    val rhs = ExprParser(rhsToks + Tok(TokKind.EOF, ""), knownFunctions + fnName).parseExpression()
                    val paramPatterns = params.joinToString(", ") { "${it}_" }
                    return ParsedStatement("$fnName[$paramPatterns] := ${rhs.code}", CalcExpressionKind.FUNCTION_DEF)
                }

                // Case 2: Variable assignment a = 5 or x_{1} = 3/2 (single user symbol not referenced in RHS)
                val singleSym = tryParseSingleUserSymbol(lhsToks)
                if (singleSym != null) {
                    val rhs = ExprParser(rhsToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                    val rhsSyms = CalcDependencyGraph.extractSymbols(rhs.code).referencedSymbols
                    if (singleSym !in rhsSyms) {
                        return ParsedStatement("$singleSym = ${rhs.code}", CalcExpressionKind.ASSIGNMENT)
                    }
                }

                // Case 3: Equation
                val lhs = ExprParser(lhsToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                val rhs = ExprParser(rhsToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                return ParsedStatement("${lhs.code} == ${rhs.code}", CalcExpressionKind.EQUATION)
            }

            // Explicit ==, !=, <=, >=, <, >
            val opStr = when (opTok.kind) {
                TokKind.EQ -> "=="
                TokKind.NEQ -> "!="
                TokKind.LEQ -> "<="
                TokKind.GEQ -> ">="
                TokKind.LT -> "<"
                TokKind.GT -> ">"
                else -> "=="
            }
            val lhs = ExprParser(lhsToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
            val rhs = ExprParser(rhsToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
            return ParsedStatement("${lhs.code} $opStr ${rhs.code}", CalcExpressionKind.EQUATION)
        }

        val expr = ExprParser(tokens, knownFunctions).parseExpression()
        val kind = classifyWoxi(expr.code)
        return ParsedStatement(expr.code, kind)
    }

    private fun findTopLevelRelationOrAssign(tokens: List<Tok>): Int? {
        var paren = 0
        var brace = 0
        var bracket = 0
        var envDepth = 0
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when (t.kind) {
                TokKind.LPAREN -> paren++
                TokKind.RPAREN -> paren--
                TokKind.LBRACE -> brace++
                TokKind.RBRACE -> brace--
                TokKind.LBRACKET -> bracket++
                TokKind.RBRACKET -> bracket--
                TokKind.CMD -> {
                    if (t.text == "begin") envDepth++
                    else if (t.text == "end") envDepth--
                }
                TokKind.EQ, TokKind.COLON_EQ, TokKind.NEQ, TokKind.LEQ, TokKind.GEQ, TokKind.LT, TokKind.GT -> {
                    if (paren == 0 && brace == 0 && bracket == 0 && envDepth == 0) {
                        return i
                    }
                }
                else -> {}
            }
            i++
        }
        return null
    }

    private fun tryParseFunctionDefLhs(tokens: List<Tok>): Pair<String, List<String>>? {
        if (tokens.size < 4) return null
        val openIdx = tokens.indexOfFirst { it.kind == TokKind.LPAREN }
        if (openIdx <= 0 || tokens.last().kind != TokKind.RPAREN) return null

        val fnName = tryParseSingleUserSymbol(tokens.subList(0, openIdx)) ?: return null
        val inner = tokens.subList(openIdx + 1, tokens.size - 1)
        if (inner.isEmpty()) return null

        val params = ArrayList<String>()
        var start = 0
        for (i in 0..inner.size) {
            if (i == inner.size || inner[i].kind == TokKind.COMMA) {
                val slice = inner.subList(start, i)
                val param = tryParseSingleUserSymbol(slice) ?: return null
                params.add(param)
                start = i + 1
            }
        }
        return fnName to params
    }

    private fun tryParseSingleUserSymbol(tokens: List<Tok>): String? {
        if (tokens.isEmpty()) return null
        val parser = ExprParser(tokens + Tok(TokKind.EOF, ""), emptySet())
        val base = parser.tryConsumePlainSymbol() ?: return null
        if (!parser.isAtEnd()) return null
        if (base in BUILTIN_CONSTANTS_SET) return null
        return base
    }

    // -------------------------------------------------------------------------
    // Recursive-Descent Expression Parser
    // -------------------------------------------------------------------------

    private enum class Prec { ADD, MUL, UNARY, POW, ATOM }

    private data class Expr(val code: String, val prec: Prec)

    private class ExprParser(
        private val tokens: List<Tok>,
        private val knownFunctions: Set<String>,
        private var pos: Int = 0,
    ) {
        private var pipeDepth: Int = 0

        fun isAtEnd(): Boolean = peek().kind == TokKind.EOF

        private fun peek(offset: Int = 0): Tok {
            val idx = pos + offset
            return if (idx < tokens.size) tokens[idx] else Tok(TokKind.EOF, "")
        }

        private fun advance(): Tok {
            val t = peek()
            if (pos < tokens.size - 1) pos++
            return t
        }

        private fun match(kind: TokKind): Boolean {
            if (peek().kind == kind) {
                advance()
                return true
            }
            return false
        }

        fun tryConsumePlainSymbol(): String? {
            val t = peek()
            val base = when {
                t.kind == TokKind.IDENT -> {
                    advance()
                    t.text
                }
                t.kind == TokKind.CMD && t.text in GREEK_LETTERS -> {
                    advance()
                    GREEK_LETTERS.getValue(t.text)
                }
                t.kind == TokKind.CMD && t.text in TEXT_WRAPPER_CMDS -> {
                    advance()
                    val inner = consumeRawGroupText()
                    if (inner.isNotEmpty() && inner[0].isLetter() && inner.all { it.isLetterOrDigit() }) inner else return null
                }
                else -> return null
            }
            if (peek().kind == TokKind.UNDERSCORE) {
                advance()
                val sub = consumeSubscriptSuffix()
                return base + sub
            }
            return base
        }

        fun parseExpression(): Expr = parseAdditive()

        private fun parseAdditive(): Expr {
            var left = parseMultiplicative()
            while (peek().kind == TokKind.PLUS || peek().kind == TokKind.MINUS) {
                val op = advance().text
                val right = parseMultiplicative()
                val rhsCode = if (right.prec == Prec.ADD) "(${right.code})" else right.code
                left = Expr("${left.code} $op $rhsCode", Prec.ADD)
            }
            return left
        }

        private fun parseMultiplicative(): Expr {
            var left = parseUnary()
            while (true) {
                val next = peek()
                when {
                    next.kind == TokKind.STAR -> {
                        advance()
                        val right = parseUnary()
                        left = combineMul(left, right)
                    }
                    next.kind == TokKind.SLASH -> {
                        advance()
                        val right = parseUnary()
                        left = combineDiv(left, right)
                    }
                    canStartImplicitFactor(next) -> {
                        val right = parseUnary()
                        left = combineMul(left, right)
                    }
                    else -> break
                }
            }
            return left
        }

        private fun canStartImplicitFactor(t: Tok): Boolean = when (t.kind) {
            TokKind.NUMBER, TokKind.IDENT, TokKind.LPAREN, TokKind.LBRACE -> true
            TokKind.PIPE -> pipeDepth == 0
            TokKind.CMD -> t.text != "to" && t.text != "rightarrow" && t.text != "end"
            else -> false
        }

        private fun parseUnary(): Expr {
            if (match(TokKind.PLUS)) {
                return parseUnary()
            }
            if (match(TokKind.MINUS)) {
                val inner = parseUnary()
                val code = when (inner.prec) {
                    Prec.ADD, Prec.UNARY -> "-(${inner.code})"
                    else -> "-${inner.code}"
                }
                return Expr(code, Prec.UNARY)
            }
            return parsePower()
        }

        private fun parsePower(): Expr {
            var base = parsePostfix()
            if (match(TokKind.CARET)) {
                val exp = parseScriptAtom()
                val baseCode = if (base.prec < Prec.ATOM) "(${base.code})" else base.code
                val expCode = if (exp.prec < Prec.ATOM) "(${exp.code})" else exp.code
                base = Expr("$baseCode^$expCode", Prec.POW)
            }
            return base
        }

        private fun parsePostfix(): Expr {
            var expr = parsePrimary()
            while (match(TokKind.BANG)) {
                val inner = if (expr.prec < Prec.ATOM) "(${expr.code})" else expr.code
                expr = Expr("$inner!", Prec.ATOM)
            }
            return expr
        }

        private fun parseScriptAtom(): Expr {
            if (peek().kind == TokKind.LBRACE) {
                return parseBracedGroup()
            }
            if (match(TokKind.MINUS)) {
                val inner = parsePrimary()
                return Expr("-${inner.code}", Prec.UNARY)
            }
            if (match(TokKind.PLUS)) {
                return parsePrimary()
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Expr {
            val t = peek()
            return when (t.kind) {
                TokKind.NUMBER -> {
                    advance()
                    Expr(t.text, Prec.ATOM)
                }
                TokKind.LPAREN -> parseParenExpr()
                TokKind.LBRACE -> parseBracedGroup()
                TokKind.LBRACKET -> {
                    advance()
                    val inner = parseExpression()
                    match(TokKind.RBRACKET)
                    Expr(inner.code, inner.prec)
                }
                TokKind.PIPE -> {
                    advance()
                    pipeDepth++
                    val inner = parseExpression()
                    pipeDepth--
                    match(TokKind.PIPE)
                    Expr("Abs[${inner.code}]", Prec.ATOM)
                }
                TokKind.IDENT -> parseIdentifierOrCall()
                TokKind.CMD -> parseCommand()
                else -> {
                    advance()
                    Expr(t.text, Prec.ATOM)
                }
            }
        }

        private fun parseParenExpr(): Expr {
            advance() // '('
            val inner = parseExpression()
            match(TokKind.RPAREN)
            return when (inner.prec) {
                Prec.ATOM -> inner
                else -> Expr("(${inner.code})", Prec.ATOM)
            }
        }

        private fun parseBracedGroup(): Expr {
            advance() // '{'
            val inner = parseExpression()
            match(TokKind.RBRACE)
            return inner
        }

        private fun parseIdentifierOrCall(): Expr {
            val rawName = advance().text
            var name = rawName

            if (peek().kind == TokKind.UNDERSCORE) {
                advance()
                name += consumeSubscriptSuffix()
            }

            // Map Euler's constant `e` -> `E` (when not subscripted)
            if (name == "e") {
                return Expr("E", Prec.ATOM)
            }

            // Check for user function call f(x) or g(x, y)
            if (peek().kind == TokKind.LPAREN) {
                val savePos = pos
                val args = tryParseCommaArgsInParens()
                if (args != null) {
                    val isMultiArg = args.size > 1
                    val isKnownFn = name in knownFunctions || name in DEFAULT_USER_FUNCTION_NAMES
                    if (isMultiArg || isKnownFn) {
                        val argStr = args.joinToString(", ") { it.code }
                        return Expr("$name[$argStr]", Prec.ATOM)
                    }
                }
                pos = savePos
            }

            return Expr(name, Prec.ATOM)
        }

        private fun tryParseCommaArgsInParens(): List<Expr>? {
            if (!match(TokKind.LPAREN)) return null
            if (peek().kind == TokKind.RPAREN) {
                advance()
                return emptyList()
            }
            val args = ArrayList<Expr>()
            args.add(parseExpression())
            while (match(TokKind.COMMA)) {
                args.add(parseExpression())
            }
            if (!match(TokKind.RPAREN)) return null
            return args
        }

        private fun parseCommand(): Expr {
            val cmd = advance().text
            return when (cmd) {
                "frac", "dfrac", "tfrac" -> parseFracOrDerivative()
                "sqrt" -> parseSqrt()
                "int" -> parseIntegral()
                "sum" -> parseBigOp("Sum")
                "prod" -> parseBigOp("Product")
                "lim" -> parseLimit()
                "binom", "dbinom", "tbinom" -> {
                    val n = parseBracedOrSingleArg()
                    val k = parseBracedOrSingleArg()
                    Expr("Binomial[${n.code}, ${k.code}]", Prec.ATOM)
                }
                "begin" -> parseEnvironment()
                "pi" -> Expr("Pi", Prec.ATOM)
                "infty" -> Expr("Infinity", Prec.ATOM)
                "lfloor" -> {
                    val inner = parseExpression()
                    if (peek().kind == TokKind.CMD && peek().text == "rfloor") advance()
                    Expr("Floor[${inner.code}]", Prec.ATOM)
                }
                "lceil" -> {
                    val inner = parseExpression()
                    if (peek().kind == TokKind.CMD && peek().text == "rceil") advance()
                    Expr("Ceiling[${inner.code}]", Prec.ATOM)
                }
                in TEXT_WRAPPER_CMDS -> {
                    val inner = consumeRawGroupText().trim()
                    if (inner in MATH_FUNC_MAP) {
                        parseMathFunction(inner)
                    } else if (inner.isEmpty()) {
                        Expr("", Prec.ATOM)
                    } else {
                        var name = inner.filter { it.isLetterOrDigit() }
                        if (peek().kind == TokKind.UNDERSCORE) {
                            advance()
                            name += consumeSubscriptSuffix()
                        }
                        if (name == "e") Expr("E", Prec.ATOM) else Expr(name, Prec.ATOM)
                    }
                }
                in GREEK_LETTERS -> {
                    var name = GREEK_LETTERS.getValue(cmd)
                    if (peek().kind == TokKind.UNDERSCORE) {
                        advance()
                        name += consumeSubscriptSuffix()
                    }
                    Expr(name, Prec.ATOM)
                }
                in MATH_FUNC_MAP -> parseMathFunction(cmd)
                else -> Expr(cmd, Prec.ATOM)
            }
        }

        private fun parseFracOrDerivative(): Expr {
            val numToks = consumeBracedOrSingleTokens()
            val denToks = consumeBracedOrSingleTokens()

            val deriv = tryParseDerivativeOp(numToks, denToks)
            if (deriv != null) {
                val (innerExprToks, variable, order) = deriv
                val target = if (innerExprToks != null) {
                    ExprParser(innerExprToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                } else {
                    parseMultiplicative()
                }
                val cleanTarget = stripOuterParens(target.code)
                return if (order == null) {
                    Expr("D[$cleanTarget, $variable]", Prec.ATOM)
                } else {
                    Expr("D[$cleanTarget, {$variable, $order}]", Prec.ATOM)
                }
            }

            val num = ExprParser(numToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
            val den = ExprParser(denToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
            return combineDiv(num, den)
        }

        private data class DerivativeSpec(
            val inlineExprTokens: List<Tok>?,
            val variable: String,
            val order: String?,
        )

        private fun tryParseDerivativeOp(numToks: List<Tok>, denToks: List<Tok>): DerivativeSpec? {
            if (numToks.isEmpty() || denToks.size < 2) return null
            val numNorm = unwrapTextDifferential(numToks)
            val denNorm = unwrapTextDifferential(denToks)

            val isD = isDifferentialToken(numNorm[0]) && isDifferentialToken(denNorm[0])
            if (!isD) return null

            // Check order on numerator: d^n ... vs d ...
            var numIdx = 1
            var order: String? = null
            if (numIdx < numNorm.size && numNorm[numIdx].kind == TokKind.CARET) {
                val (ordToks, nextIdx) = readScriptTokens(numNorm, numIdx + 1)
                order = ExprParser(ordToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
                numIdx = nextIdx
            }

            // Parse denominator: d <var> (^n)?
            val denParser = ExprParser(denNorm.subList(1, denNorm.size) + Tok(TokKind.EOF, ""), knownFunctions)
            val variable = denParser.tryConsumePlainSymbol() ?: return null
            if (order != null) {
                if (!denParser.match(TokKind.CARET)) return null
                val denOrder = denParser.parseScriptAtom().code
                if (denOrder != order || !denParser.isAtEnd()) return null
            } else if (!denParser.isAtEnd()) {
                return null
            }

            val restNum = if (numIdx < numNorm.size) numNorm.subList(numIdx, numNorm.size) else null
            return DerivativeSpec(restNum, variable, order)
        }

        private fun parseSqrt(): Expr {
            var rootDegree: Expr? = null
            if (match(TokKind.LBRACKET)) {
                rootDegree = parseExpression()
                match(TokKind.RBRACKET)
            }
            val radicand = parseBracedOrSingleArg()
            return if (rootDegree == null || rootDegree.code == "2") {
                Expr("Sqrt[${radicand.code}]", Prec.ATOM)
            } else {
                Expr("Surd[${radicand.code}, ${rootDegree.code}]", Prec.ATOM)
            }
        }

        private fun parseIntegral(): Expr {
            var lower: Expr? = null
            var upper: Expr? = null
            repeat(2) {
                if (peek().kind == TokKind.UNDERSCORE && lower == null) {
                    advance()
                    lower = parseScriptAtom()
                } else if (peek().kind == TokKind.CARET && upper == null) {
                    advance()
                    upper = parseScriptAtom()
                }
            }

            // Scan ahead at depth 0 for a trailing differential `d <var>`
            val diffMatch = findDifferentialAtDepthZero()
            val integrand: Expr
            val variable: String
            if (diffMatch != null) {
                val (diffStart, diffEnd, diffVar) = diffMatch
                val bodyToks = tokens.subList(pos, diffStart)
                pos = diffEnd
                integrand = if (bodyToks.isEmpty()) {
                    Expr("1", Prec.ATOM)
                } else {
                    ExprParser(bodyToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                }
                variable = diffVar
            } else if (peek().kind == TokKind.CMD && peek().text in FRAC_CMDS) {
                // Handle `\int \frac{dx}{x}` or `\int \frac{dx}{1 + x^2}`
                val savePos = pos
                advance()
                val numToks = consumeBracedOrSingleTokens()
                val denToks = consumeBracedOrSingleTokens()
                val numNorm = unwrapTextDifferential(numToks)
                val fracDiffVar = extractPureDifferentialVar(numNorm)
                if (fracDiffVar != null) {
                    val den = ExprParser(denToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression()
                    integrand = combineDiv(Expr("1", Prec.ATOM), den)
                    variable = fracDiffVar
                } else {
                    pos = savePos
                    integrand = parseExpression()
                    variable = primaryVariable(integrand.code)
                }
            } else {
                integrand = parseExpression()
                variable = primaryVariable(integrand.code)
            }

            val lo = lower
            val hi = upper
            val spec = if (lo != null && hi != null) {
                "{$variable, ${lo.code}, ${hi.code}}"
            } else {
                variable
            }
            return Expr("Integrate[${stripOuterParens(integrand.code)}, $spec]", Prec.ATOM)
        }

        private data class DiffMatch(val startIdx: Int, val endIdx: Int, val variable: String)

        private fun findDifferentialAtDepthZero(): DiffMatch? {
            var paren = 0
            var brace = 0
            var bracket = 0
            var i = pos
            while (i < tokens.size && tokens[i].kind != TokKind.EOF) {
                val t = tokens[i]
                when (t.kind) {
                    TokKind.LPAREN -> paren++
                    TokKind.RPAREN -> {
                        if (paren == 0) break
                        paren--
                    }
                    TokKind.LBRACE -> brace++
                    TokKind.RBRACE -> {
                        if (brace == 0) break
                        brace--
                    }
                    TokKind.LBRACKET -> bracket++
                    TokKind.RBRACKET -> {
                        if (bracket == 0) break
                        bracket--
                    }
                    TokKind.COMMA, TokKind.AMP, TokKind.DOUBLE_BACKSLASH -> {
                        if (paren == 0 && brace == 0 && bracket == 0) break
                    }
                    else -> {}
                }
                if (paren == 0 && brace == 0 && bracket == 0) {
                    val match = matchDifferentialAt(i)
                    if (match != null) return match
                }
                i++
            }
            return null
        }

        private fun matchDifferentialAt(startIdx: Int): DiffMatch? {
            var i = startIdx
            val t = tokens[i]
            if (t.kind == TokKind.IDENT && t.text == "d") {
                i++
            } else if (t.kind == TokKind.CMD && t.text in TEXT_WRAPPER_CMDS) {
                val innerStart = i + 1
                if (innerStart + 2 < tokens.size &&
                    tokens[innerStart].kind == TokKind.LBRACE &&
                    tokens[innerStart + 1].kind == TokKind.IDENT &&
                    tokens[innerStart + 1].text == "d" &&
                    tokens[innerStart + 2].kind == TokKind.RBRACE
                ) {
                    i = innerStart + 3
                } else {
                    return null
                }
            } else {
                return null
            }

            if (i >= tokens.size) return null
            val subParser = ExprParser(tokens, knownFunctions, pos = i)
            val v = subParser.tryConsumePlainSymbol() ?: return null
            if (v in BUILTIN_CONSTANTS_SET) return null
            return DiffMatch(startIdx, subParser.pos, v)
        }

        private fun extractPureDifferentialVar(toks: List<Tok>): String? {
            if (toks.size < 2 || !isDifferentialToken(toks[0])) return null
            val p = ExprParser(toks.subList(1, toks.size) + Tok(TokKind.EOF, ""), knownFunctions)
            val v = p.tryConsumePlainSymbol() ?: return null
            return if (p.isAtEnd()) v else null
        }

        private fun parseBigOp(head: String): Expr {
            var lowerToks: List<Tok>? = null
            var upperToks: List<Tok>? = null
            repeat(2) {
                if (peek().kind == TokKind.UNDERSCORE && lowerToks == null) {
                    advance()
                    lowerToks = consumeBracedOrSingleTokens()
                } else if (peek().kind == TokKind.CARET && upperToks == null) {
                    advance()
                    upperToks = consumeBracedOrSingleTokens()
                }
            }
            val body = parseMultiplicative()

            val lToks = lowerToks.orEmpty()
            val eqIdx = lToks.indexOfFirst { it.kind == TokKind.EQ }
            val variable: String
            val startExpr: String
            if (eqIdx > 0) {
                variable = ExprParser(lToks.subList(0, eqIdx) + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
                startExpr = ExprParser(lToks.subList(eqIdx + 1, lToks.size) + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
            } else {
                variable = if (lToks.isNotEmpty()) {
                    ExprParser(lToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
                } else {
                    "i"
                }
                startExpr = "1"
            }
            val uToks = upperToks
            val endExpr = if (!uToks.isNullOrEmpty()) {
                ExprParser(uToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
            } else {
                "Infinity"
            }
            return Expr("$head[${stripOuterParens(body.code)}, {$variable, $startExpr, $endExpr}]", Prec.ATOM)
        }

        private fun parseLimit(): Expr {
            var subToks: List<Tok> = emptyList()
            if (match(TokKind.UNDERSCORE)) {
                subToks = consumeBracedOrSingleTokens()
            }
            val body = parseMultiplicative()

            val arrowIdx = subToks.indexOfFirst {
                it.kind == TokKind.CMD && (it.text == "to" || it.text == "rightarrow")
            }
            if (arrowIdx <= 0) {
                return Expr("Limit[${body.code}, x -> 0]", Prec.ATOM)
            }
            val variable = ExprParser(subToks.subList(0, arrowIdx) + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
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

            val target = ExprParser(targetToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression().code
            val cleanBody = stripOuterParens(body.code)
            return if (direction != null) {
                Expr("Limit[$cleanBody, $variable -> $target, Direction -> \"$direction\"]", Prec.ATOM)
            } else {
                Expr("Limit[$cleanBody, $variable -> $target]", Prec.ATOM)
            }
        }

        private fun parseMathFunction(cmd: String): Expr {
            var baseArg: Expr? = null
            var powerExp: Expr? = null

            repeat(2) {
                if (peek().kind == TokKind.UNDERSCORE && baseArg == null) {
                    advance()
                    baseArg = parseScriptAtom()
                } else if (peek().kind == TokKind.CARET && powerExp == null) {
                    advance()
                    powerExp = parseScriptAtom()
                }
            }

            val args: List<Expr> = when {
                peek().kind == TokKind.LPAREN -> tryParseCommaArgsInParens() ?: listOf(parseTightFunctionArg())
                peek().kind == TokKind.LBRACE -> listOf(parseBracedGroup())
                else -> listOf(parseTightFunctionArg())
            }

            val base = baseArg
            val pow = powerExp

            // Handle inverse trig/hyperbolic: \sin^{-1}(x) -> ArcSin[x]
            if (pow?.code == "-1" && cmd in INVERSE_FUNC_MAP) {
                val invHead = INVERSE_FUNC_MAP.getValue(cmd)
                return Expr("$invHead[${args.joinToString(", ") { it.code }}]", Prec.ATOM)
            }

            val callCode = if (cmd == "log" && base != null) {
                "Log[${base.code}, ${args.joinToString(", ") { it.code }}]"
            } else {
                val head = MATH_FUNC_MAP.getValue(cmd)
                "$head[${args.joinToString(", ") { it.code }}]"
            }

            return if (pow != null) {
                val expCode = if (pow.prec < Prec.ATOM) "(${pow.code})" else pow.code
                Expr("$callCode^$expCode", Prec.POW)
            } else {
                Expr(callCode, Prec.ATOM)
            }
        }

        private fun parseTightFunctionArg(): Expr {
            // Parses argument of bare `\sin 2x`, `\cos \frac{\pi}{2}`, `\sin x^2`
            // without swallowing a subsequent trig/log function like `\cos x` in `\sin x \cos x`.
            var left = parseUnary()
            while (true) {
                val next = peek()
                if (next.kind == TokKind.STAR) {
                    advance()
                    left = combineMul(left, parseUnary())
                } else if (next.kind == TokKind.SLASH) {
                    advance()
                    left = combineDiv(left, parseUnary())
                } else if (next.kind == TokKind.NUMBER || next.kind == TokKind.IDENT ||
                    (next.kind == TokKind.CMD && (next.text in GREEK_LETTERS || next.text == "pi" || next.text in FRAC_CMDS || next.text == "sqrt"))
                ) {
                    left = combineMul(left, parsePower())
                } else {
                    break
                }
            }
            return left
        }

        private fun parseEnvironment(): Expr {
            val envName = consumeRawGroupText().trim()
            val rows = ArrayList<List<Expr>>()
            var currentRow = ArrayList<Expr>()
            var cellToks = ArrayList<Tok>()
            var nestedEnv = 0

            while (!isAtEnd()) {
                val t = peek()
                if (t.kind == TokKind.CMD && t.text == "begin") {
                    nestedEnv++
                    cellToks.add(advance())
                    continue
                }
                if (t.kind == TokKind.CMD && t.text == "end") {
                    if (nestedEnv == 0) {
                        advance()
                        consumeRawGroupText() // consume {envName}
                        break
                    }
                    nestedEnv--
                    cellToks.add(advance())
                    continue
                }
                if (nestedEnv == 0 && t.kind == TokKind.AMP) {
                    advance()
                    currentRow.add(ExprParser(cellToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression())
                    cellToks = ArrayList()
                    continue
                }
                if (nestedEnv == 0 && t.kind == TokKind.DOUBLE_BACKSLASH) {
                    advance()
                    currentRow.add(ExprParser(cellToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression())
                    rows.add(currentRow)
                    currentRow = ArrayList()
                    cellToks = ArrayList()
                    continue
                }
                cellToks.add(advance())
            }

            if (cellToks.isNotEmpty() || currentRow.isNotEmpty()) {
                if (cellToks.isNotEmpty()) {
                    currentRow.add(ExprParser(cellToks + Tok(TokKind.EOF, ""), knownFunctions).parseExpression())
                }
                if (currentRow.isNotEmpty()) {
                    rows.add(currentRow)
                }
            }

            val matrixLiteral = "{${rows.joinToString(", ") { row -> "{${row.joinToString(", ") { it.code }}}" }}}"
            return when (envName) {
                "vmatrix" -> Expr("Det[$matrixLiteral]", Prec.ATOM)
                else -> Expr(matrixLiteral, Prec.ATOM)
            }
        }

        private fun parseBracedOrSingleArg(): Expr {
            if (peek().kind == TokKind.LBRACE) {
                return parseBracedGroup()
            }
            return parsePrimary()
        }

        private fun consumeBracedOrSingleTokens(): List<Tok> {
            if (peek().kind == TokKind.LBRACE) {
                advance() // '{'
                val result = ArrayList<Tok>()
                var depth = 1
                while (!isAtEnd() && depth > 0) {
                    val t = advance()
                    if (t.kind == TokKind.LBRACE) depth++
                    else if (t.kind == TokKind.RBRACE) {
                        depth--
                        if (depth == 0) break
                    }
                    result.add(t)
                }
                return result
            }
            return listOf(advance())
        }

        private fun consumeRawGroupText(): String {
            val toks = consumeBracedOrSingleTokens()
            return toks.joinToString("") { it.text }
        }

        private fun consumeSubscriptSuffix(): String {
            val toks = consumeBracedOrSingleTokens()
            return toks.joinToString("") { tok ->
                when {
                    tok.kind == TokKind.CMD && tok.text in GREEK_LETTERS -> GREEK_LETTERS.getValue(tok.text)
                    else -> tok.text.filter { it.isLetterOrDigit() }
                }
            }
        }

        private fun combineMul(left: Expr, right: Expr): Expr {
            val l = if (left.prec == Prec.ADD) "(${left.code})" else left.code
            val r = if (right.prec == Prec.ADD || right.prec == Prec.UNARY) "(${right.code})" else right.code
            return Expr("$l*$r", Prec.MUL)
        }

        private fun combineDiv(num: Expr, den: Expr): Expr {
            val n = if (num.prec == Prec.ADD) "(${num.code})" else num.code
            val d = if (den.prec <= Prec.UNARY) "(${den.code})" else den.code
            return Expr("$n/$d", Prec.MUL)
        }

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

        private fun unwrapTextDifferential(toks: List<Tok>): List<Tok> {
            val out = ArrayList<Tok>(toks.size)
            var i = 0
            while (i < toks.size) {
                val t = toks[i]
                if (t.kind == TokKind.CMD && t.text in TEXT_WRAPPER_CMDS &&
                    i + 3 < toks.size &&
                    toks[i + 1].kind == TokKind.LBRACE &&
                    toks[i + 3].kind == TokKind.RBRACE
                ) {
                    out.add(toks[i + 2])
                    i += 4
                } else {
                    out.add(t)
                    i++
                }
            }
            return out
        }

        private fun isDifferentialToken(t: Tok): Boolean =
            (t.kind == TokKind.IDENT && t.text == "d") ||
                (t.kind == TokKind.CMD && t.text == "partial")

        private fun readScriptTokens(toks: List<Tok>, startIdx: Int): Pair<List<Tok>, Int> {
            if (startIdx >= toks.size) return emptyList<Tok>() to startIdx
            if (toks[startIdx].kind == TokKind.LBRACE) {
                var depth = 1
                var i = startIdx + 1
                val result = ArrayList<Tok>()
                while (i < toks.size && depth > 0) {
                    val t = toks[i]
                    if (t.kind == TokKind.LBRACE) depth++
                    else if (t.kind == TokKind.RBRACE) {
                        depth--
                        if (depth == 0) {
                            i++
                            break
                        }
                    }
                    result.add(t)
                    i++
                }
                return result to i
            }
            return listOf(toks[startIdx]) to (startIdx + 1)
        }
    }

    private val PREFERRED_VARS = listOf("x", "t", "y", "z", "u", "n", "k")

    private val CALCULUS_PREFIXES = listOf("Integrate[", "D[", "Sum[", "Product[", "Limit[")

    private val FRAC_CMDS = setOf("frac", "dfrac", "tfrac")

    private val TEXT_WRAPPER_CMDS = setOf("mathrm", "text", "mathbf", "mathit", "operatorname", "rm")

    private val DEFAULT_USER_FUNCTION_NAMES = setOf("f", "g", "h", "F", "G", "H")

    private val BUILTIN_CONSTANTS_SET = setOf("Pi", "E", "I", "Infinity", "e")

    private val ASCII_MATH_KEYWORDS = listOf(
        "arcsin", "arccos", "arctan",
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
        "tr" to "Tr",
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
    )
}
