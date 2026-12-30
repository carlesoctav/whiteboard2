package com.whiteboard2.course

data class CourseIssue(
    /** Where it is, such as "ito/problem ito-1-a/solution". */
    val path: String,
    val message: String,
    /** An error blocks publishing. A warning doesn't. */
    val isError: Boolean = true,
)

/** Rules a course must meet before it reaches the tablet. Doesn't judge whether the math is right. */
object CourseValidator {
    private val ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
    private val HTML_TAG = Regex("</?[a-zA-Z][a-zA-Z0-9]*(\\s[^<>]*)?/?>")
    private val CODE = Regex("```[\\s\\S]*?```|`[^`\\n]*`")
    private val ENVIRONMENT = Regex("\\\\(begin|end)\\{([^}]*)}")
    private val UNSUPPORTED = Regex("\\\\(label|ref|eqref|cite|newcommand|renewcommand|def|usepackage|includegraphics)(?![a-zA-Z])")
    private const val MIN_READ_WORDS = 250
    private const val MAX_FIGURE = 60_000
    private val FIGURE_HEIGHTS = 120..700
    private val WORD = Regex("\\S+")
    private val URL = Regex("(?i)(https?:)?//[a-z0-9.-]+\\.[a-z]{2,}[^\"'\\s<)]*")
    private val ACTIVE_SVG = Regex("(?i)<\\s*(script|foreignObject|image|iframe|a|animate|set|style)\\b|\\son[a-z]+\\s*=|javascript:")
    private val FRAME = Regex("(?i)<\\s*(iframe|object|embed|link|base|meta|form)\\b")

    fun isValidId(id: String): Boolean = id.length <= 80 && ID.matches(id)

    /** Checks [chapter]. [otherChapters] are the rest of the course, for `needs` and duplicate ids. */
    fun validate(chapter: CourseChapter, otherChapters: List<CourseChapter> = emptyList()): List<CourseIssue> {
        val issues = ArrayList<CourseIssue>()
        fun error(path: String, message: String) { issues += CourseIssue("${chapter.id}/$path", message) }
        fun warn(path: String, message: String) { issues += CourseIssue("${chapter.id}/$path", message, isError = false) }
        fun text(path: String, value: String, required: Boolean = true) {
            if (value.isBlank()) {
                if (required) error(path, "is empty")
                return
            }
            mathProblems(value).forEach { error(path, it) }
            if (HTML_TAG.containsMatchIn(withoutMathAndCode(value))) error(path, "has raw HTML, use Markdown")
            val shown = figureIdsIn(value)
            shown.filter { id -> chapter.figures.none { it.id == id } }.forEach { error(path, "shows figure '$it', which doesn't exist") }
            if (Regex.fromLiteral("![[").findAll(CODE.replace(value, " ")).count() > shown.size) {
                error(path, "must have ${figureMark("id")} on a line of its own")
            }
        }

        if (!isValidId(chapter.id)) error("id", "must be lowercase words joined by '-'")
        if (chapter.title.isBlank()) error("title", "is empty")
        if (chapter.kps.isEmpty()) error("kps", "a chapter needs at least one kp")

        val otherKps = otherChapters.flatMap { it.kps }
        val otherKpIds = otherKps.map { it.id }.toSet()
        val otherProblemIds = otherChapters.flatMap { c -> c.problems.map { it.id } }.toSet()
        val kpIds = chapter.kps.map { it.id }.toSet()

        duplicates(chapter.kps.map { it.id }).forEach { error("kp $it", "id is used twice") }
        val otherStepIds = otherKps.flatMap { kp -> kp.steps.filter { it.kind != StepKind.PROBLEM }.map { it.id } }.toSet()
        duplicates(chapter.kps.flatMap { it.steps }.map { it.id }).forEach { error("step $it", "id is used twice") }
        duplicates(chapter.problems.map { it.id }).forEach { error("problem $it", "id is used twice") }

        for (kp in chapter.kps) {
            val at = "kp ${kp.id}"
            if (!isValidId(kp.id) || kp.id == QUIZ_SCOPE) error(at, "id must be lowercase words joined by '-', and not '$QUIZ_SCOPE'")
            if (kp.id in otherKpIds) error(at, "id is already used in another chapter")
            if (kp.title.isBlank()) error("$at/title", "is empty")
            if (kp.steps.none { it.kind == StepKind.READ }) error("$at/steps", "needs at least one 'read' step")
            if (kp.examples.isEmpty()) error("$at/steps", "needs at least one 'example' step")
            for (step in kp.steps) {
                val stepAt = "$at/step ${step.id}"
                if (step.kind == StepKind.PROBLEM) {
                    if (chapter.kpProblems(kp.id).none { it.id == step.id }) {
                        error(stepAt, "isn't a problem of this kp with use=kp")
                    }
                    if (step.text.isNotBlank() || step.solution.isNotBlank()) error(stepAt, "a problem step has only an id")
                    continue
                }
                if (!isValidId(step.id)) error(stepAt, "id must be lowercase words joined by '-'")
                if (step.id in otherStepIds) error(stepAt, "id is already used in another chapter")
                if (chapter.problems.any { it.id == step.id }) error(stepAt, "has the same id as a problem")
                if (step.title.isBlank()) error("$stepAt/title", "is empty")
                text("$stepAt/text", step.text)
                val words = WORD.findAll(step.text).count()
                if (step.kind == StepKind.READ && words < MIN_READ_WORDS) {
                    warn("$stepAt/text", "has only $words words: explain it fully, with motivation and the reason why, or merge it with another page")
                }
                text("$stepAt/solution", step.solution, required = step.kind == StepKind.EXAMPLE)
                if (step.kind == StepKind.READ && step.solution.isNotBlank()) error("$stepAt/solution", "is only for an example")
            }
            if (chapter.kpFigureIds(kp.id).isEmpty()) warn(at, "has no figure: add one, unless a picture really wouldn't help")
            for (need in kp.needs) {
                if (need !in kpIds && need !in otherKpIds) {
                    error("$at/needs", "'$need' doesn't exist: add it, as a missing semester chapter if the book doesn't teach it")
                }
            }

            val shown = chapter.kpProblems(kp.id)
            if (shown.size !in 3..6) error("$at/problems", "has ${shown.size} problems with use=kp, needs 3 to 6 (4 is best)")
            if (shown.isNotEmpty() && shown.none { it.kind == ProblemKind.DO }) error("$at/problems", "needs at least one 'do' problem")
            if (shown.isNotEmpty() && shown.none { it.kind.isUnderstanding }) {
                error("$at/problems", "needs at least one 'why', 'break', 'connect' or 'prove' problem")
            }
            if (chapter.problems.count { it.kpId == kp.id && it.use == ProblemUse.REVIEW } < 2) {
                warn("$at/problems", "has fewer than 2 problems with use=review")
            }
        }

        for (problem in chapter.problems) {
            val at = "problem ${problem.id}"
            if (!isValidId(problem.id)) error(at, "id must be lowercase words joined by '-'")
            if (problem.id in otherProblemIds) error(at, "id is already used in another chapter")
            if (problem.kpId !in kpIds) error(at, "kp_id '${problem.kpId}' isn't a kp in this chapter")
            text("$at/question", problem.question)
            text("$at/solution", problem.solution)
            problem.keyPoints.forEach { text("$at/key_points", it) }
            if (problem.kind.isUnderstanding && problem.keyPoints.isEmpty()) {
                error("$at/key_points", "are required for '${problem.kind.name.lowercase()}' problems")
            }
        }

        duplicates(chapter.figures.map { it.id }).forEach { error("figure $it", "id is used twice") }
        val otherFigureIds = otherChapters.flatMap { c -> c.figures.map { it.id } }.toSet()
        val usedFigureIds = (chapter.kps.flatMap { it.steps }.flatMap { listOf(it.text, it.solution) } +
            chapter.problems.flatMap { listOf(it.question, it.solution) }).flatMap(::figureIdsIn).toSet()
        for (figure in chapter.figures) {
            val at = "figure ${figure.id}"
            if (figure.id in otherFigureIds) error(at, "id is already used in another chapter")
            if (figure.id !in usedFigureIds) warn(at, "isn't shown anywhere: put ${figureMark(figure.id)} on a line of its own")
            text("$at/caption", figure.caption)
            figureProblems(figure).forEach { error(at, it) }
        }

        val quiz = chapter.quizProblems
        if (quiz.size !in 3..8) error("quiz", "has ${quiz.size} problems with use=quiz, needs 3 to 8 (5 or 6 is best)")
        if (quiz.isNotEmpty() && (quiz.none { it.kind == ProblemKind.DO } || quiz.none { it.kind.isUnderstanding })) {
            error("quiz", "must mix 'do' problems with understanding problems")
        }
        if (quiz.isNotEmpty() && quiz.none { it.difficulty == Difficulty.HARD }) warn("quiz", "has no hard problem")

        findCycle(chapter.kps + otherKps)?.let { error("needs", "form a loop: ${it.joinToString(" -> ")}") }
        return issues
    }

    /** Problems in the id, size and code of [figure]. Its picture can still be wrong. */
    fun figureProblems(figure: CourseFigure): List<String> = buildList {
        val code = figure.code.trim()
        if (!isValidId(figure.id)) add("id must be lowercase words joined by '-'")
        if (figure.height !in FIGURE_HEIGHTS) add("height must be ${FIGURE_HEIGHTS.first} to ${FIGURE_HEIGHTS.last}")
        if (code.isEmpty()) { add("code is empty"); return@buildList }
        if (code.length > MAX_FIGURE) add("code is ${code.length} characters, at most $MAX_FIGURE")
        URL.findAll(code).map { it.value }.firstOrNull { "www.w3.org/" !in it }?.let { add("can't load anything from the internet: $it") }
        FigurePage.unknownColors(code).forEach { add("uses the unknown color var(--$it), use ${FigurePage.LIGHT.keys.joinToString()}") }
        when (figure.kind) {
            FigureKind.DRAWN -> {
                if (!code.startsWith("<svg") || !code.endsWith("</svg>")) add("must be exactly one <svg> element")
                if ("viewBox" !in code.substringBefore('>')) add("the <svg> needs a viewBox, so that it fits every screen")
                ACTIVE_SVG.find(code)?.let { add("can't use '${it.value.trim()}' in a drawn figure") }
            }
            FigureKind.INTERACTIVE -> {
                if ("<script" !in code) add("has no <script>: make it a drawn figure")
                FRAME.find(code)?.let { add("can't use '${it.value.trim()}'") }
            }
        }
    }

    /** Problems in the math of [text] that would stop KaTeX from showing it. */
    fun mathProblems(text: String): List<String> {
        val found = ArrayList<String>()
        val spans = splitMath(CODE.replace(text, " ")) ?: return listOf("has a '$' or '$$' that is never closed (write \\$ for money)")
        for (math in spans.math) {
            val shown = math.trim().take(40)
            if (math.isBlank()) { found += "has empty math"; continue }
            var depth = 0
            var i = 0
            var broken = false
            while (i < math.length) {
                when (math[i]) {
                    '\\' -> i++
                    '{' -> depth++
                    '}' -> if (--depth < 0) broken = true
                }
                i++
            }
            if (broken || depth != 0) found += "has unbalanced { } in: $shown"
            if (Regex("\\\\left(?![a-zA-Z])").findAll(math).count() != Regex("\\\\right(?![a-zA-Z])").findAll(math).count()) {
                found += "has \\left without \\right in: $shown"
            }
            val open = ArrayDeque<String>()
            for (m in ENVIRONMENT.findAll(math)) {
                if (m.groupValues[1] == "begin") {
                    open.addLast(m.groupValues[2])
                } else if (open.removeLastOrNull() != m.groupValues[2]) {
                    found += "has mismatched \\begin and \\end in: $shown"
                }
            }
            if (open.isNotEmpty()) found += "has \\begin{${open.last()}} without \\end in: $shown"
            UNSUPPORTED.find(math)?.let { found += "uses ${it.value}, which the app can't show" }
        }
        if (Regex("\\\\[(\\[]").containsMatchIn(spans.text)) found += "uses \\( or \\[, write math in $ or $$"
        return found
    }

    private class Spans(val math: List<String>, val text: String)

    private fun splitMath(text: String): Spans? {
        val math = ArrayList<String>()
        val rest = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length) {
                rest.append(text, i, i + 2)
                i += 2
                continue
            }
            if (text[i] != '$') {
                rest.append(text[i++])
                continue
            }
            val mark = if (text.startsWith("$$", i)) "$$" else "$"
            var end = i + mark.length
            while (end < text.length && !text.startsWith(mark, end)) {
                // An inline formula can't cross a blank line, so this is an unclosed one.
                if (mark == "$" && text.startsWith("\n\n", end)) return null
                end += if (text[end] == '\\') 2 else 1
            }
            if (end >= text.length) return null
            math += text.substring(i + mark.length, end)
            rest.append(' ')
            i = end + mark.length
        }
        return Spans(math, rest.toString())
    }

    private fun withoutMathAndCode(text: String): String = CODE.replace(text, " ").let { splitMath(it)?.text ?: it }

    private fun duplicates(ids: List<String>): Set<String> = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    private fun findCycle(kps: List<CourseKp>): List<String>? {
        val needs = kps.associate { it.id to it.needs }
        val done = HashSet<String>()
        val path = ArrayList<String>()
        fun visit(id: String): List<String>? {
            val seenAt = path.indexOf(id)
            if (seenAt >= 0) return path.subList(seenAt, path.size) + id
            if (id in done) return null
            path += id
            for (next in needs[id].orEmpty()) visit(next)?.let { return it }
            path.removeAt(path.lastIndex)
            done += id
            return null
        }
        for (id in needs.keys) visit(id)?.let { return it }
        return null
    }
}
