package com.whiteboard2.calc

data class CalcSymbolInfo(
    val definedSymbols: List<String>,
    val referencedSymbols: List<String>,
    val definedFunctions: Set<String> = emptySet(),
)

/** The LaTeX was recognized, but could not be turned into an expression. */
internal val CalcCell.hasLatexError: Boolean
    get() = status == CalcCellStatus.ERROR && latex.isNotBlank() && woxiOverride == null && woxiInput.isBlank()

data class CalcDependencyGraph(
    val edges: Map<String, List<String>>,
    val reverseEdges: Map<String, List<String>>,
    val symbolProducers: Map<String, String>,
    val cyclicCellIds: Set<String>,
    val duplicateDefinitions: Map<String, List<String>>,
    /** For each cell, all cells whose definitions have to run before it. */
    val upstreamCells: Map<String, Set<String>> = emptyMap(),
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
        val ancestors = upstreamCells[targetCellId].orEmpty().filterTo(LinkedHashSet()) { it !in cyclicCellIds }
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
        // Transpiler output that Woxi does not protect
        private val UNPROTECTED_BUILTINS: Set<String> = setOf("FromAbove", "FromBelow")

        // Every argument after the first is an iterator: x, {x, a, b} or x -> a
        private val ITERATOR_HEADS: Set<String> = setOf(
            "Integrate", "Sum", "Product", "Limit", "D", "Table",
            "NIntegrate", "NSum", "NProduct", "Do", "Series", "Plot",
        )

        // The second argument is a variable or a list of variables
        private val SOLVE_HEADS: Set<String> = setOf("Solve", "NSolve", "Reduce")

        // Assignments in the arguments of these are local, delayed or never run
        private val SCOPING_HEADS: Set<String> = setOf("Module", "Block", "With", "Function", "Hold")

        fun extractSymbols(woxiInput: String): CalcSymbolInfo {
            val analysis = CellAnalysis(woxiInput)
            return CalcSymbolInfo(
                definedSymbols = analysis.definitions.map { it.symbol }.distinct(),
                referencedSymbols = analysis.referenced.toList(),
                definedFunctions = analysis.definitions.filter { it.isFunction }.mapTo(LinkedHashSet()) { it.symbol },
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
            val analysisById = sorted.associate { it.id to CellAnalysis(definingInput(it)) }
            val definersBySymbol = LinkedHashMap<String, MutableList<Definer>>()
            for ((idx, cell) in sorted.withIndex()) {
                for (definition in analysisById.getValue(cell.id).definitions) {
                    definersBySymbol.getOrPut(definition.symbol) { mutableListOf() }.add(Definer(cell.id, idx, definition))
                }
            }

            val symbolProducers = LinkedHashMap<String, String>()
            val duplicateDefinitions = LinkedHashMap<String, List<String>>()
            for ((sym, definers) in definersBySymbol) {
                symbolProducers[sym] = definers.last().cellId
                val duplicates = definers.groupBy { it.definition.key }.values
                    .map { sameKey -> sameKey.map { it.cellId }.distinct() }
                    .filter { it.size > 1 }
                    .flatten()
                    .distinct()
                if (duplicates.isNotEmpty()) duplicateDefinitions[sym] = duplicates
            }

            val linksById = HashMap<String, List<Link>>(sorted.size)
            val edgesMut = LinkedHashMap<String, LinkedHashSet<String>>()
            val reverseMut = LinkedHashMap<String, LinkedHashSet<String>>()
            for (cell in sorted) {
                edgesMut[cell.id] = LinkedHashSet()
                reverseMut[cell.id] = LinkedHashSet()
            }

            for ((cellIdx, cell) in sorted.withIndex()) {
                val links = analysisById.getValue(cell.id).references.flatMap { ref ->
                    producersOf(definersBySymbol[ref.symbol].orEmpty(), cell.id, cellIdx).map { Link(ref, it) }
                }
                linksById[cell.id] = links
                for (link in links) {
                    edgesMut.getValue(link.producer.cellId).add(cell.id)
                    reverseMut.getValue(cell.id).add(link.producer.cellId)
                }
            }

            val edges = edgesMut.mapValues { (_, v) -> v.toList() }
            val reverseEdges = reverseMut.mapValues { (_, v) -> v.toList() }
            val cyclicCellIds = detectCycles(sorted.map { it.id }, edges) { scc ->
                // Functions may call each other recursively, because their bodies only run when they are called.
                scc.any { id -> linksById.getValue(id).any { it.producer.cellId in scc && !it.reference.isDelayed } }
            }

            return CalcDependencyGraph(
                edges = edges,
                reverseEdges = reverseEdges,
                symbolProducers = symbolProducers,
                cyclicCellIds = cyclicCellIds,
                duplicateDefinitions = duplicateDefinitions,
                upstreamCells = sorted.associate { it.id to upstreamOf(it.id, linksById, cyclicCellIds) },
            )
        }

        /** The cell's input. If its LaTeX was not understood, only what the left side of its first `=` defines. */
        private fun definingInput(cell: CalcCell): String {
            if (!cell.hasLatexError || '=' !in cell.latex) return cell.effectiveWoxiInput
            return LatexToWoxiTranspiler.transpile(cell.latex.substringBefore('=') + "= 1")
        }

        /**
         * The definers of one symbol that a cell uses. In page order the nearest preceding one wins, otherwise the
         * first one (Marimo out-of-order support). A function uses one definer per argument pattern, such as `f[0]`
         * and `f[n_]`.
         */
        private fun producersOf(definers: List<Definer>, cellId: String, cellIdx: Int): List<Definer> {
            val ownKeys = definers.filter { it.cellId == cellId }.map { it.definition.key }
            val nearest = definers.lastOrNull { it.cellIdx < cellIdx }
                ?: definers.firstOrNull { it.cellId == cellId }
                ?: definers.firstOrNull()
                ?: return emptyList()
            if (!nearest.definition.isFunction) return listOf(nearest)
            return definers
                .filter { it.definition.isFunction && it.definition.key !in ownKeys }
                .groupBy { it.definition.key }
                .values
                .mapNotNull { sameKey ->
                    sameKey.lastOrNull { it.cellIdx < cellIdx } ?: if (ownKeys.isEmpty()) sameKey.first() else null
                }
        }

        /**
         * With `x = 5`, `y = x^2` and `Integrate[y, {x, 0, 1}]` in three cells, the integral needs `y` as a function of
         * `x`. So the value of an iterator variable is left out for the variables used under that iterator.
         */
        private fun upstreamOf(
            targetId: String,
            linksById: Map<String, List<Link>>,
            cyclicCellIds: Set<String>,
        ): Set<String> {
            val upstream = LinkedHashSet<String>()
            val start = targetId to emptySet<String>()
            val visited = hashSetOf(start)
            val queue = ArrayDeque(listOf(start))
            while (queue.isNotEmpty()) {
                val (cellId, unset) = queue.removeFirst()
                for ((ref, producer) in linksById.getValue(cellId)) {
                    if (ref.symbol in unset || producer.cellId == targetId) continue
                    upstream.add(producer.cellId)
                    if (producer.cellId in cyclicCellIds) continue
                    val next = producer.cellId to
                        if (producer.definition.isFunction) emptySet() else unset + ref.iterators
                    if (visited.add(next)) queue.addLast(next)
                }
            }
            return upstream
        }

        private fun detectCycles(
            nodeIds: List<String>,
            edges: Map<String, List<String>>,
            isRealCycle: (Set<String>) -> Boolean,
        ): Set<String> {
            // Tarjan's SCC algorithm: any SCC of size > 1 or with a self-loop can be cyclic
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
                    val hasLoop = scc.size > 1 || v in edges[v].orEmpty()
                    if (hasLoop && isRealCycle(scc.toSet())) cyclic.addAll(scc)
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
                            if (prev != '=' && prev != '!' && prev != '<' && prev != '>' && prev != ':' && next != '=' &&
                                !stmt.startsWith("=!=", i)
                            ) {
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

        private data class Definition(
            val symbol: String,
            /** The symbol, or for a function its left side without pattern names, such as `f[_, 0]`. */
            val key: String,
            val isFunction: Boolean,
        )

        private data class Reference(
            val symbol: String,
            /** Variables that a surrounding Integrate, Sum, Solve, ... leaves without a value. */
            val iterators: Set<String>,
            /** Used in the body of a `f[x_] := ...` definition, so only needed once f is called. */
            val isDelayed: Boolean,
        )

        private data class Definer(val cellId: String, val cellIdx: Int, val definition: Definition)

        private data class Link(val reference: Reference, val producer: Definer)

        private data class Scope(
            val params: Set<String> = emptySet(),
            val iterators: Set<String> = emptySet(),
            val delayedFunction: String? = null,
        )

        /** What one cell defines and uses. */
        private class CellAnalysis(woxiInput: String) {
            val definitions = LinkedHashSet<Definition>()
            val references = LinkedHashSet<Reference>()

            /** Symbols the cell uses without having defined them before. */
            val referenced = LinkedHashSet<String>()

            init {
                for (stmt in splitTopLevelStatements(woxiInput)) readStatement(stmt, Scope())
            }

            private fun readStatement(stmt: String, scope: Scope) {
                val trimmed = stmt.trim()
                if (trimmed.isEmpty()) return
                val op = findTopLevelAssignmentOp(trimmed)
                if (op != null) {
                    val (opStart, opLen) = op
                    val lhs = trimmed.substring(0, opStart).trim()
                    val rhs = trimmed.substring(opStart + opLen).trim()
                    if (readAssignment(lhs, rhs, isDelayed = opLen == 2, scope)) return
                } else if (readCallWithAssignment(trimmed, scope)) {
                    return
                }
                scan(trimmed, scope)
            }

            private fun readAssignment(lhs: String, rhs: String, isDelayed: Boolean, scope: Scope): Boolean {
                val targets = assignmentTargets(lhs) ?: return false
                val function = targets.singleOrNull()?.takeIf { it.isFunction }
                val bodyScope = scope.copy(
                    params = scope.params + patternNames(lhs),
                    delayedFunction = function?.symbol?.takeIf { isDelayed },
                )
                if (function != null) scan(lhs.substring(lhs.indexOf('[') + 1), bodyScope)
                // `a = b = 5` defines both
                if (isDelayed) scan(rhs, bodyScope) else readStatement(rhs, bodyScope)
                definitions.addAll(targets)
                return true
            }

            /** `Det[A = {{1, 2}, {3, 4}}]` also defines A. */
            private fun readCallWithAssignment(expr: String, scope: Scope): Boolean {
                val open = expr.indexOf('[')
                if (open <= 0 || !expr.endsWith("]")) return false
                val head = expr.substring(0, open).trim()
                if (!isSimpleIdentifier(head) || head in SCOPING_HEADS) return false
                if (findMatchingBracket(expr, open) != expr.lastIndex) return false
                readCall(head, expr.substring(open + 1, expr.lastIndex), scope, ::readStatement)
                return true
            }

            private fun readCall(head: String, argsContent: String, scope: Scope, readArg: (String, Scope) -> Unit) {
                addReference(head, scope)
                val args = splitTopLevelArgs(argsContent)
                when (head) {
                    in ITERATOR_HEADS -> {
                        val specs = args.drop(1)
                        val variables = specs.map(::iteratorVariable)
                        readArg(args[0], scope.copy(iterators = scope.iterators + variables.filterNotNull()))
                        for ((idx, spec) in specs.withIndex()) {
                            // Bounds can use the iterators before them
                            val specScope = scope.copy(iterators = scope.iterators + variables.take(idx).filterNotNull())
                            scan(variables[idx]?.let { spec.replaceFirst(it, "") } ?: spec, specScope)
                        }
                    }
                    in SOLVE_HEADS -> {
                        val variables = solveVariables(args.getOrElse(1) { "" })
                        readArg(args[0], scope.copy(iterators = scope.iterators + variables))
                        for ((idx, arg) in args.withIndex()) {
                            if (idx > 1 || (idx == 1 && variables.isEmpty())) scan(arg, scope)
                        }
                    }
                    else -> for (arg in args) readArg(arg, scope)
                }
            }

            private fun scan(expr: String, scope: Scope) {
                var i = 0
                while (i < expr.length) {
                    val c = expr[i]
                    if (c == '"') {
                        i = skipString(expr, i)
                        continue
                    }
                    if (!c.isLetter() && c != '$') {
                        i++
                        continue
                    }
                    val start = i
                    while (i < expr.length && isIdentifierPart(expr[i])) i++
                    val ident = expr.substring(start, i)

                    // Skip the name of a pattern like `x_`
                    if (i < expr.length && expr[i] == '_') continue

                    var open = i
                    while (open < expr.length && expr[open].isWhitespace()) open++
                    if (open < expr.length && expr[open] == '[' && (ident in ITERATOR_HEADS || ident in SOLVE_HEADS)) {
                        val close = findMatchingBracket(expr, open)
                        if (close > open) {
                            readCall(ident, expr.substring(open + 1, close), scope, ::scan)
                            i = close + 1
                            continue
                        }
                    }
                    addReference(ident, scope)
                }
            }

            private fun addReference(ident: String, scope: Scope) {
                if (ident in scope.params || ident in scope.iterators || isBuiltin(ident)) return
                if (ident == scope.delayedFunction) return
                val own = definitions.filter { it.symbol == ident }
                if (own.isEmpty()) referenced.add(ident)
                // Other cells can still add patterns to a function that is defined here
                if (own.all { it.isFunction }) {
                    references.add(Reference(ident, scope.iterators, isDelayed = scope.delayedFunction != null))
                }
            }
        }

        /** The definitions made by the left side of an assignment, or null if it is not a plain definition. */
        private fun assignmentTargets(lhs: String): List<Definition>? {
            if (isSimpleIdentifier(lhs)) {
                return if (isBuiltin(lhs)) null else listOf(Definition(lhs, lhs, isFunction = false))
            }
            if (lhs.startsWith("{") && lhs.endsWith("}")) {
                return splitTopLevelArgs(lhs.substring(1, lhs.length - 1))
                    .flatMap { assignmentTargets(it.trim()) ?: return null }
            }
            val open = lhs.indexOf('[')
            if (open <= 0) return null
            val name = lhs.substring(0, open).trim()
            if (!isSimpleIdentifier(name) || isBuiltin(name)) return null
            val rest = lhs.substring(findMatchingBracket(lhs, open) + 1).trim()
            if (rest.isNotEmpty() && !rest.startsWith("/;")) return null
            val key = lhs.replace(PATTERN_NAME, "_").filterNot { it.isWhitespace() }
            return listOf(Definition(name, key, isFunction = true))
        }

        private val PATTERN_NAME = Regex("""[\p{L}$][\p{L}\p{N}$]*_""")

        private fun patternNames(lhs: String): Set<String> =
            PATTERN_NAME.findAll(lhs).mapTo(HashSet()) { it.value.dropLast(1) }

        private fun iteratorVariable(spec: String): String? {
            val trimmed = spec.trim()
            val first = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                splitTopLevelArgs(trimmed.substring(1, trimmed.length - 1)).first()
            } else {
                trimmed.substringBefore("->")
            }
            return first.trim().takeIf { isSimpleIdentifier(it) && !isBuiltin(it) }
        }

        private fun solveVariables(spec: String): Set<String> =
            spec.trim().removeSurrounding("{", "}").split(',').map { it.trim() }
                .takeIf { names -> names.all { isSimpleIdentifier(it) } }
                .orEmpty()
                .toSet()

        private fun isIdentifierPart(c: Char): Boolean = c.isLetterOrDigit() || c == '$'

        private fun isSimpleIdentifier(s: String): Boolean =
            s.isNotEmpty() && s[0].isLetter() && s.all(::isIdentifierPart)

        private fun isBuiltin(ident: String): Boolean = ident[0] == '$' || ident in WolframBuiltins.NAMES || ident in UNPROTECTED_BUILTINS

        /** Returns the index after the string literal that starts at [start]. */
        private fun skipString(s: String, start: Int): Int {
            var i = start + 1
            while (i < s.length && s[i] != '"') i += if (s[i] == '\\') 2 else 1
            return i + 1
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
