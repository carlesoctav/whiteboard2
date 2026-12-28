package com.whiteboard2.calc

data class CalcSymbolInfo(
    val definedSymbols: List<String>,
    val referencedSymbols: List<String>,
    val definedFunctions: Set<String> = emptySet(),
)

data class CalcDependencyGraph(
    val edges: Map<String, List<String>>,
    val reverseEdges: Map<String, List<String>>,
    val symbolProducers: Map<String, String>,
    val cyclicCellIds: Set<String>,
    val duplicateDefinitions: Map<String, List<String>>,
) {
    fun downstreamExecutionOrder(
        changedCellIds: Set<String>,
        cells: List<CalcCell>,
    ): List<String> {
        if (changedCellIds.isEmpty()) return emptyList()
        val orderById = cells.associate { it.id to it.order }
        val reachable = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        for (id in changedCellIds) {
            if (id in orderById && reachable.add(id)) {
                queue.addLast(id)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (next in edges[current].orEmpty()) {
                if (reachable.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        return topologicalSort(reachable, orderById)
    }

    fun upstreamAncestorsInOrder(
        targetCellId: String,
        cells: List<CalcCell>,
    ): List<String> {
        val orderById = cells.associate { it.id to it.order }
        val ancestors = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        for (parent in reverseEdges[targetCellId].orEmpty()) {
            if (parent != targetCellId && parent !in cyclicCellIds && ancestors.add(parent)) {
                queue.addLast(parent)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (parent in reverseEdges[current].orEmpty()) {
                if (parent != targetCellId && parent !in cyclicCellIds && ancestors.add(parent)) {
                    queue.addLast(parent)
                }
            }
        }
        return topologicalSort(ancestors, orderById)
    }

    fun topologicalOrder(cells: List<CalcCell>): List<String> {
        val orderById = cells.associate { it.id to it.order }
        return topologicalSort(orderById.keys, orderById)
    }

    private fun topologicalSort(
        subset: Set<String>,
        orderById: Map<String, Int>,
    ): List<String> {
        val inDegree = HashMap<String, Int>(subset.size)
        for (id in subset) {
            var deg = 0
            for (parent in reverseEdges[id].orEmpty()) {
                if (parent in subset && parent != id) deg++
            }
            inDegree[id] = deg
        }

        val ready = subset.filter { inDegree[it] == 0 }.sortedBy { orderById.getValue(it) }.toMutableList()
        val result = ArrayList<String>(subset.size)

        while (ready.isNotEmpty()) {
            val current = ready.removeAt(0)
            result.add(current)
            for (child in edges[current].orEmpty()) {
                if (child !in subset || child == current) continue
                val nextDeg = inDegree.getValue(child) - 1
                inDegree[child] = nextDeg
                if (nextDeg == 0) {
                    val childOrder = orderById.getValue(child)
                    val insertIdx = ready.indexOfFirst { orderById.getValue(it) > childOrder }
                    if (insertIdx < 0) ready.add(child) else ready.add(insertIdx, child)
                }
            }
        }

        if (result.size < subset.size) {
            val remaining = subset.filter { it !in result }.sortedBy { orderById.getValue(it) }
            result.addAll(remaining)
        }
        return result
    }

    companion object {
        private val WOLFRAM_BUILTIN_CONSTANTS: Set<String> = setOf(
            "Pi", "E", "I", "D", "N",
            "Infinity", "ComplexInfinity", "Indeterminate",
            "True", "False", "Null", "None", "All", "Automatic",
            "GoldenRatio", "EulerGamma", "Catalan", "Degree",
            "Direction", "FromAbove", "FromBelow",
        )

        private val BINDING_HEADS: Set<String> = setOf(
            "Integrate", "Sum", "Product", "Limit", "D", "Table",
        )

        fun extractSymbols(woxiInput: String): CalcSymbolInfo {
            if (woxiInput.isBlank()) {
                return CalcSymbolInfo(emptyList(), emptyList(), emptySet())
            }
            val statements = splitTopLevelStatements(woxiInput)
            val defined = LinkedHashSet<String>()
            val definedFunctions = LinkedHashSet<String>()
            val referenced = LinkedHashSet<String>()

            for (stmt in statements) {
                val trimmed = stmt.trim()
                if (trimmed.isEmpty()) continue

                val assignIdx = findTopLevelAssignmentOp(trimmed)
                if (assignIdx != null) {
                    val (opStart, opLen) = assignIdx
                    val lhs = trimmed.substring(0, opStart).trim()
                    val rhs = trimmed.substring(opStart + opLen).trim()
                    val parsedLhs = parseAssignmentLhs(lhs)
                    if (parsedLhs != null) {
                        val (symName, boundParams, isFn) = parsedLhs
                        val localBound = HashSet<String>(boundParams)
                        val rhsRefs = scanReferencedIdentifiers(rhs, localBound)
                        for (r in rhsRefs) {
                            if (r !in defined || r == symName) {
                                // Note: self-reference (e.g. a = a + 1) stays in referenced so cycle detection catches it
                                referenced.add(r)
                            }
                        }
                        defined.add(symName)
                        if (isFn) definedFunctions.add(symName)
                        continue
                    }
                }

                val exprRefs = scanReferencedIdentifiers(trimmed, emptySet())
                for (r in exprRefs) {
                    if (r !in defined) {
                        referenced.add(r)
                    }
                }
            }

            return CalcSymbolInfo(
                definedSymbols = defined.toList(),
                referencedSymbols = referenced.toList(),
                definedFunctions = definedFunctions,
            )
        }

        fun annotateCells(cells: List<CalcCell>): List<CalcCell> =
            cells.map { cell ->
                val info = extractSymbols(cell.effectiveWoxiInput)
                if (cell.definedSymbols == info.definedSymbols && cell.referencedSymbols == info.referencedSymbols) {
                    cell
                } else {
                    cell.copy(
                        definedSymbols = info.definedSymbols,
                        referencedSymbols = info.referencedSymbols,
                    )
                }
            }

        fun knownFunctionsIn(cells: List<CalcCell>, excludeCellId: String? = null): Set<String> {
            val result = LinkedHashSet<String>()
            for (cell in cells) {
                if (cell.id == excludeCellId) continue
                result.addAll(extractSymbols(cell.effectiveWoxiInput).definedFunctions)
            }
            return result
        }

        fun build(cells: List<CalcCell>): CalcDependencyGraph {
            val sorted = cells.sortedBy { it.order }
            val indexById = sorted.withIndex().associate { (i, c) -> c.id to i }
            val definersBySymbol = LinkedHashMap<String, MutableList<String>>()
            val infoByCell = HashMap<String, CalcSymbolInfo>(sorted.size)

            for (cell in sorted) {
                val info = extractSymbols(cell.effectiveWoxiInput)
                infoByCell[cell.id] = info
                for (sym in info.definedSymbols) {
                    definersBySymbol.getOrPut(sym) { mutableListOf() }.add(cell.id)
                }
            }

            val symbolProducers = LinkedHashMap<String, String>()
            val duplicateDefinitions = LinkedHashMap<String, List<String>>()
            for ((sym, ids) in definersBySymbol) {
                symbolProducers[sym] = ids.last()
                if (ids.size > 1) {
                    duplicateDefinitions[sym] = ids.toList()
                }
            }

            val edgesMut = LinkedHashMap<String, LinkedHashSet<String>>()
            val reverseMut = LinkedHashMap<String, LinkedHashSet<String>>()
            for (cell in sorted) {
                edgesMut[cell.id] = LinkedHashSet()
                reverseMut[cell.id] = LinkedHashSet()
            }

            for ((cellIdx, cell) in sorted.withIndex()) {
                val info = infoByCell.getValue(cell.id)
                for (ref in info.referencedSymbols) {
                    val definers = definersBySymbol[ref] ?: continue
                    // Prefer nearest preceding definer in page order; fallback to first definer (Marimo out-of-order support)
                    val producerId = definers
                        .filter { indexById.getValue(it) < cellIdx }
                        .maxByOrNull { indexById.getValue(it) }
                        ?: if (cell.id in definers) cell.id else definers.first()

                    edgesMut.getValue(producerId).add(cell.id)
                    reverseMut.getValue(cell.id).add(producerId)
                }
            }

            val edges = edgesMut.mapValues { (_, v) -> v.toList() }
            val reverseEdges = reverseMut.mapValues { (_, v) -> v.toList() }
            val cyclicCellIds = detectCycles(sorted.map { it.id }, edges)

            return CalcDependencyGraph(
                edges = edges,
                reverseEdges = reverseEdges,
                symbolProducers = symbolProducers,
                cyclicCellIds = cyclicCellIds,
                duplicateDefinitions = duplicateDefinitions,
            )
        }

        private fun detectCycles(
            nodeIds: List<String>,
            edges: Map<String, List<String>>,
        ): Set<String> {
            // Tarjan's SCC algorithm: any SCC of size > 1 or with a self-loop is cyclic
            var index = 0
            val indices = HashMap<String, Int>()
            val lowLink = HashMap<String, Int>()
            val onStack = HashSet<String>()
            val stack = ArrayDeque<String>()
            val cyclic = LinkedHashSet<String>()

            fun strongConnect(v: String) {
                indices[v] = index
                lowLink[v] = index
                index++
                stack.addLast(v)
                onStack.add(v)

                for (w in edges[v].orEmpty()) {
                    if (w !in indices) {
                        strongConnect(w)
                        lowLink[v] = minOf(lowLink.getValue(v), lowLink.getValue(w))
                    } else if (w in onStack) {
                        lowLink[v] = minOf(lowLink.getValue(v), indices.getValue(w))
                    }
                }

                if (lowLink.getValue(v) == indices.getValue(v)) {
                    val scc = ArrayList<String>()
                    while (true) {
                        val w = stack.removeLast()
                        onStack.remove(w)
                        scc.add(w)
                        if (w == v) break
                    }
                    if (scc.size > 1) {
                        cyclic.addAll(scc)
                    } else {
                        val only = scc[0]
                        if (only in edges[only].orEmpty()) {
                            cyclic.add(only)
                        }
                    }
                }
            }

            for (id in nodeIds) {
                if (id !in indices) {
                    strongConnect(id)
                }
            }
            return cyclic
        }

        internal fun splitTopLevelStatements(input: String): List<String> {
            val result = ArrayList<String>()
            var paren = 0
            var bracket = 0
            var brace = 0
            var inString = false
            var start = 0
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (inString) {
                    if (c == '\\' && i + 1 < input.length) {
                        i += 2
                        continue
                    }
                    if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '(' -> paren++
                        ')' -> paren--
                        '[' -> bracket++
                        ']' -> bracket--
                        '{' -> brace++
                        '}' -> brace--
                        ';' -> if (paren == 0 && bracket == 0 && brace == 0) {
                            result.add(input.substring(start, i))
                            start = i + 1
                        }
                    }
                }
                i++
            }
            result.add(input.substring(start))
            return result
        }

        internal fun findTopLevelAssignmentOp(stmt: String): Pair<Int, Int>? {
            var paren = 0
            var bracket = 0
            var brace = 0
            var inString = false
            var i = 0
            while (i < stmt.length) {
                val c = stmt[i]
                if (inString) {
                    if (c == '\\' && i + 1 < stmt.length) {
                        i += 2
                        continue
                    }
                    if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '(' -> paren++
                        ')' -> paren--
                        '[' -> bracket++
                        ']' -> bracket--
                        '{' -> brace++
                        '}' -> brace--
                        ':' -> if (paren == 0 && bracket == 0 && brace == 0 && i + 1 < stmt.length && stmt[i + 1] == '=') {
                            return i to 2
                        }
                        '=' -> if (paren == 0 && bracket == 0 && brace == 0) {
                            val prev = if (i > 0) stmt[i - 1] else '\u0000'
                            val next = if (i + 1 < stmt.length) stmt[i + 1] else '\u0000'
                            if (prev != '=' && prev != '!' && prev != '<' && prev != '>' && prev != ':' && next != '=') {
                                return i to 1
                            }
                            if (next == '=') i++
                        }
                    }
                }
                i++
            }
            return null
        }

        private data class ParsedLhs(
            val name: String,
            val boundParams: List<String>,
            val isFunction: Boolean,
        )

        private fun parseAssignmentLhs(lhs: String): ParsedLhs? {
            if (isSimpleIdentifier(lhs)) {
                return ParsedLhs(lhs, emptyList(), isFunction = false)
            }
            val openBracket = lhs.indexOf('[')
            if (openBracket > 0 && lhs.endsWith("]")) {
                val fnName = lhs.substring(0, openBracket).trim()
                if (!isSimpleIdentifier(fnName)) return null
                val argsRaw = lhs.substring(openBracket + 1, lhs.length - 1).trim()
                if (argsRaw.isEmpty()) return ParsedLhs(fnName, emptyList(), isFunction = true)
                val params = argsRaw.split(',').map { arg ->
                    val cleaned = arg.trim()
                    val underscoreIdx = cleaned.indexOf('_')
                    if (underscoreIdx > 0) cleaned.substring(0, underscoreIdx) else cleaned
                }
                if (params.all { isSimpleIdentifier(it) }) {
                    return ParsedLhs(fnName, params, isFunction = true)
                }
            }
            return null
        }

        private fun isSimpleIdentifier(s: String): Boolean {
            if (s.isEmpty()) return false
            if (!s[0].isLetter()) return false
            return s.all { it.isLetterOrDigit() }
        }

        private fun scanReferencedIdentifiers(
            expr: String,
            boundVars: Set<String>,
        ): List<String> {
            val found = LinkedHashSet<String>()
            scanRecursive(expr, boundVars, found)
            return found.toList()
        }

        private fun scanRecursive(
            expr: String,
            boundVars: Set<String>,
            out: MutableSet<String>,
        ) {
            var i = 0
            while (i < expr.length) {
                val c = expr[i]
                if (c == '"') {
                    i++
                    while (i < expr.length) {
                        if (expr[i] == '\\' && i + 1 < expr.length) {
                            i += 2
                        } else if (expr[i] == '"') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    continue
                }
                if (c.isLetter()) {
                    val start = i
                    while (i < expr.length && expr[i].isLetterOrDigit()) i++
                    val ident = expr.substring(start, i)

                    // Skip whitespace to check if followed by '['
                    var j = i
                    while (j < expr.length && expr[j].isWhitespace()) j++
                    val isCall = j < expr.length && expr[j] == '['

                    if (isCall && ident in BINDING_HEADS) {
                        val closeIdx = findMatchingBracket(expr, j)
                        if (closeIdx > j) {
                            val argsContent = expr.substring(j + 1, closeIdx)
                            val args = splitTopLevelArgs(argsContent)
                            val localBound = HashSet<String>(boundVars)
                            val extraBound = extractBoundVarFromSpec(ident, args)
                            if (extraBound != null) {
                                localBound.add(extraBound)
                            }
                            for ((argIdx, arg) in args.withIndex()) {
                                if (argIdx == 0) {
                                    scanRecursive(arg, localBound, out)
                                } else {
                                    scanBindingSpec(arg, boundVars, extraBound, out)
                                }
                            }
                            i = closeIdx + 1
                            continue
                        }
                    }

                    // Skip pattern suffix like `x_`
                    if (i < expr.length && expr[i] == '_') {
                        while (i < expr.length && expr[i] == '_') i++
                        continue
                    }

                    if (ident !in boundVars && isUserSymbol(ident, isCall)) {
                        out.add(ident)
                    }
                    continue
                }
                i++
            }
        }

        private fun scanBindingSpec(
            spec: String,
            outerBound: Set<String>,
            boundVar: String?,
            out: MutableSet<String>,
        ) {
            val trimmed = spec.trim()
            if (trimmed == boundVar) return
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val inner = splitTopLevelArgs(trimmed.substring(1, trimmed.length - 1))
                for ((idx, item) in inner.withIndex()) {
                    if (idx == 0 && item.trim() == boundVar) continue
                    scanRecursive(item, outerBound, out)
                }
                return
            }
            val arrowIdx = trimmed.indexOf("->")
            if (arrowIdx > 0) {
                val lhs = trimmed.substring(0, arrowIdx).trim()
                val rhs = trimmed.substring(arrowIdx + 2).trim()
                if (lhs != boundVar) {
                    scanRecursive(lhs, outerBound, out)
                }
                scanRecursive(rhs, outerBound, out)
                return
            }
            scanRecursive(trimmed, outerBound, out)
        }

        private fun extractBoundVarFromSpec(head: String, args: List<String>): String? {
            if (args.size < 2) return null
            val spec = args[1].trim()
            if (head == "Limit") {
                val arrowIdx = spec.indexOf("->")
                if (arrowIdx > 0) {
                    val v = spec.substring(0, arrowIdx).trim()
                    if (isSimpleIdentifier(v)) return v
                }
                return null
            }
            if (isSimpleIdentifier(spec)) return spec
            if (spec.startsWith("{") && spec.endsWith("}")) {
                val inner = splitTopLevelArgs(spec.substring(1, spec.length - 1))
                val first = inner.firstOrNull()?.trim() ?: return null
                if (isSimpleIdentifier(first)) return first
            }
            return null
        }

        private fun isUserSymbol(ident: String, isCall: Boolean): Boolean {
            if (ident in WOLFRAM_BUILTIN_CONSTANTS) return false
            val first = ident[0]
            if (first in 'A'..'Z') {
                // Multi-letter capitalized identifiers or capitalized calls (Sin[...], Det[...]) are Wolfram builtins
                if (isCall || ident.length > 1) return false
                // Single uppercase letters like A, B, M (excluding D, E, I, N handled above) are user matrix/var symbols
                return true
            }
            return true
        }

        private fun findMatchingBracket(s: String, openIdx: Int): Int {
            var depth = 0
            var inString = false
            var i = openIdx
            while (i < s.length) {
                val c = s[i]
                if (inString) {
                    if (c == '\\' && i + 1 < s.length) {
                        i += 2
                        continue
                    }
                    if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) return i
                        }
                    }
                }
                i++
            }
            return -1
        }

        private fun splitTopLevelArgs(content: String): List<String> {
            val result = ArrayList<String>()
            var paren = 0
            var bracket = 0
            var brace = 0
            var inString = false
            var start = 0
            var i = 0
            while (i < content.length) {
                val c = content[i]
                if (inString) {
                    if (c == '\\' && i + 1 < content.length) {
                        i += 2
                        continue
                    }
                    if (c == '"') inString = false
                } else {
                    when (c) {
                        '"' -> inString = true
                        '(' -> paren++
                        ')' -> paren--
                        '[' -> bracket++
                        ']' -> bracket--
                        '{' -> brace++
                        '}' -> brace--
                        ',' -> if (paren == 0 && bracket == 0 && brace == 0) {
                            result.add(content.substring(start, i))
                            start = i + 1
                        }
                    }
                }
                i++
            }
            result.add(content.substring(start))
            return result
        }
    }
}
