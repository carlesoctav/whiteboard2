package com.whiteboard2.desktop.cli

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.Difficulty
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemUse
import com.whiteboard2.course.StepKind
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A chapter as plain files, by path inside the chapter folder:
 *
 *     chapter.json                 course, title, order, level and the order of the problems
 *     01-<kp id>/kp.json           title, needs, book_pages and the order of the steps
 *     01-<kp id>/<step id>.md      a page to read, or a worked example with its solution after "## Solution"
 *     problems/<problem id>.md     question, "## Solution" and "## Key points"
 *     figures/<figure id>.svg      the code of a drawn figure, or .html for an interactive one
 *     figures/<figure id>.md       its height and its caption
 *
 * [read] gives back exactly the chapter that [write] got.
 */
internal object CourseFolder {
    const val CHAPTER_FILE = "chapter.json"
    private const val KP_FILE = "kp.json"
    private const val PROBLEMS_DIR = "problems"
    private const val FIGURES_DIR = "figures"
    private const val SOLUTION = "Solution"
    private const val KEY_POINTS = "Key points"

    private const val DEFAULT_HEIGHT = 320

    private val KP_DIR = Regex("(\\d+)-(.+)")

    /** A heading of ours at the start of a line. In the author's own text it gets a backslash in front. */
    private val HEADING = Regex("(?md)^(\\\\*)## ($SOLUTION|$KEY_POINTS)[ \\t\\r]*$")

    private val FileJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    @Serializable
    private data class ChapterFile(
        val course: String,
        val id: String,
        val title: String,
        val order: Int = 0,
        val level: CourseLevel,
        @SerialName("missing_semester") val missingSemester: Boolean = false,
        @SerialName("book_pages") val bookPages: String = "",
        /** Order of the problems. Files that aren't listed come last. */
        val problems: List<String> = emptyList(),
        /** Order of the figures. Files that aren't listed come last. */
        val figures: List<String> = emptyList(),
    )

    @Serializable
    private data class KpFile(
        val title: String,
        val needs: List<String> = emptyList(),
        @SerialName("book_pages") val bookPages: String = "",
        /** A step id for a file, or `{"problem": "<id>"}` to show a problem at that place. */
        val steps: List<JsonElement> = emptyList(),
    )

    fun write(chapter: CourseChapter): Map<String, String> {
        val files = LinkedHashMap<String, String>()
        fun add(path: String, content: String) {
            if (files.put(path, content) != null) fail("Two items would be written to $path")
        }
        checkId(chapter.courseId, "course")
        checkId(chapter.id, "chapter")
        add(
            CHAPTER_FILE,
            toJson(
                ChapterFile.serializer(),
                ChapterFile(
                    chapter.courseId, chapter.id, chapter.title, chapter.order, chapter.level, chapter.missingSemester,
                    chapter.bookPages, chapter.problems.map { it.id },
                    chapter.figures.map { it.id },
                ),
            ),
        )
        chapter.kps.forEachIndexed { i, kp ->
            checkId(kp.id, "kp")
            val dir = "%02d-%s".format(i + 1, kp.id)
            val steps = kp.steps.map { step ->
                checkId(step.id, "step")
                if (step.kind == StepKind.PROBLEM) {
                    buildJsonObject { put("problem", step.id); if (step.title.isNotEmpty()) put("title", step.title) }
                } else {
                    add("$dir/${step.id}.md", writeStep(step))
                    JsonPrimitive(step.id)
                }
            }
            add("$dir/$KP_FILE", toJson(KpFile.serializer(), KpFile(kp.title, kp.needs, kp.bookPages, steps)))
        }
        for (problem in chapter.problems) {
            checkId(problem.id, "problem")
            add("$PROBLEMS_DIR/${problem.id}.md", writeProblem(problem))
        }
        for (figure in chapter.figures) {
            checkId(figure.id, "figure")
            add("$FIGURES_DIR/${figure.id}.${extensionOf(figure.kind)}", figure.code + "\n")
            add("$FIGURES_DIR/${figure.id}.md", frontMatter("height" to figure.height.toString()) + figure.caption + "\n")
        }
        if (read(chapter.id, files) != chapter) fail("Chapter '${chapter.id}' can't be written as files without losing something")
        return files
    }

    fun read(chapterId: String, files: Map<String, String>): CourseChapter {
        checkId(chapterId, "chapter")
        val meta = fromJson(CHAPTER_FILE, files, ChapterFile.serializer())
        checkId(meta.course, "course")
        if (meta.id != chapterId) fail("$CHAPTER_FILE has the id '${meta.id}', but the folder is '$chapterId'")

        val dirs = files.keys.filter { '/' in it }.map { it.substringBefore('/') }.distinct().filter { it != PROBLEMS_DIR && it != FIGURES_DIR }
        val kpDirs = dirs.map { dir ->
            val match = KP_DIR.matchEntire(dir) ?: fail("Folder '$dir' must be named like '01-<kp id>'")
            val number = match.groupValues[1].toIntOrNull() ?: fail("Folder '$dir' has a number that is too big")
            Triple(number, checkId(match.groupValues[2], "kp"), dir)
        }.sortedWith(compareBy({ it.first }, { it.second }))
        repeated(kpDirs.map { it.second })?.let { fail("Kp '$it' has two folders") }

        val used = hashSetOf(CHAPTER_FILE)
        val kps = kpDirs.map { (_, id, dir) ->
            val kp = fromJson("$dir/$KP_FILE", files, KpFile.serializer())
            used += "$dir/$KP_FILE"
            val steps = kp.steps.map { entry ->
                val at = "$dir/$KP_FILE"
                when (entry) {
                    is JsonPrimitive -> {
                        val path = "$dir/${checkId(entry.content, "step")}.md"
                        used += path
                        readStep(path, entry.content, files[path] ?: fail("$at lists '${entry.content}', but $path doesn't exist"))
                    }
                    is JsonObject -> {
                        val problem = (entry["problem"] as? JsonPrimitive)?.contentOrNull
                        if (problem == null || (entry.keys - setOf("problem", "title")).isNotEmpty()) {
                            fail("$at: a step is a step id, or {\"problem\": \"<problem id>\"}")
                        }
                        val title = (entry["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        CourseStep(checkId(problem, "problem"), StepKind.PROBLEM, title)
                    }
                    else -> fail("$at: a step is a step id, or {\"problem\": \"<problem id>\"}")
                }
            }
            repeated(steps.map { it.id })?.let { fail("$dir/$KP_FILE lists '$it' twice") }
            CourseKp(id, kp.title, kp.needs, kp.bookPages, steps)
        }

        val problems = files.keys.filter { it.startsWith("$PROBLEMS_DIR/") }.map { path ->
            used += path
            readProblem(path, checkId(path.removePrefix("$PROBLEMS_DIR/").removeSuffix(".md"), "problem"), files.getValue(path))
        }.sortedBy { it.id }.associateBy { it.id }
        val listed = meta.problems.distinct().mapNotNull { problems[it] }

        val figures = files.keys.filter { it.startsWith("$FIGURES_DIR/") && !it.endsWith(".md") }.map { path ->
            val id = checkId(path.removePrefix("$FIGURES_DIR/").substringBeforeLast('.'), "figure")
            val kind = FigureKind.entries.firstOrNull { path.endsWith(".${extensionOf(it)}") } ?: fail("$path must end in .svg or .html")
            val about = "$FIGURES_DIR/$id.md"
            used += listOf(path, about)
            readFigure(id, kind, files.getValue(path), about, files[about] ?: fail("$path needs $about with its height and caption"))
        }.sortedBy { it.id }
        repeated(figures.map { it.id })?.let { fail("Figure '$it' has both a .svg and a .html file") }
        val figuresById = figures.associateBy { it.id }
        val listedFigures = meta.figures.distinct().mapNotNull { figuresById[it] }

        (files.keys - used).firstOrNull { it.startsWith("$FIGURES_DIR/") }?.let { fail("$it has no .svg or .html file next to it") }
        (files.keys - used).firstOrNull()?.let { path ->
            fail("$path isn't used: add its id to 'steps' in ${path.substringBefore('/')}/$KP_FILE, or remove the file")
        }
        return CourseChapter(
            courseId = meta.course,
            id = meta.id,
            title = meta.title,
            order = meta.order,
            level = meta.level,
            missingSemester = meta.missingSemester,
            bookPages = meta.bookPages,
            kps = kps,
            problems = listed + (problems.values - listed.toSet()),
            figures = listedFigures + (figures - listedFigures.toSet()),
        )
    }

    private fun writeStep(step: CourseStep): String = buildString {
        append(frontMatter("kind" to nameOf(StepKind.serializer(), step.kind), "title" to quote(step.title)))
        if (step.kind == StepKind.EXAMPLE) {
            append(escape(step.text)).append("\n\n## $SOLUTION\n\n").append(escape(step.solution)).append('\n')
        } else {
            append(step.text).append('\n')
        }
    }

    private fun readStep(path: String, id: String, raw: String): CourseStep {
        val (fields, body) = splitFrontMatter(path, raw, setOf("kind", "title"))
        val title = fields["title"].orEmpty()
        return when (val kind = enumOf(path, fields, "kind", StepKind.serializer(), null)) {
            StepKind.READ -> CourseStep(id, kind, title, body.removeSuffix("\n"))
            StepKind.EXAMPLE -> {
                val parts = sections(path, body, setOf(SOLUTION))
                CourseStep(id, kind, title, unescape(parts.getValue("")), unescape(parts[SOLUTION].orEmpty()))
            }
            StepKind.PROBLEM -> fail("$path: a problem has no page of its own. Put it in 'problems' and list it in $KP_FILE")
        }
    }

    private fun writeProblem(problem: CourseProblem): String = buildString {
        append(
            frontMatter(
                "kp_id" to problem.kpId,
                "kind" to nameOf(ProblemKind.serializer(), problem.kind),
                "use" to nameOf(ProblemUse.serializer(), problem.use),
                "difficulty" to nameOf(Difficulty.serializer(), problem.difficulty),
                "origin" to quote(problem.origin),
            ),
        )
        append(escape(problem.question)).append("\n\n## $SOLUTION\n\n").append(escape(problem.solution))
        if (problem.keyPoints.isNotEmpty()) {
            append("\n\n## $KEY_POINTS\n\n")
            append(problem.keyPoints.joinToString("\n") { "- " + it.replace("\n", "\n  ") })
        }
        append('\n')
    }

    private fun readProblem(path: String, id: String, raw: String): CourseProblem {
        val (fields, body) = splitFrontMatter(path, raw, setOf("kp_id", "kind", "use", "difficulty", "origin"))
        val parts = sections(path, body, setOf(SOLUTION, KEY_POINTS))
        return CourseProblem(
            id = id,
            kpId = checkId(fields["kp_id"] ?: fail("$path: 'kp_id' is missing"), "kp"),
            kind = enumOf(path, fields, "kind", ProblemKind.serializer(), null),
            use = enumOf(path, fields, "use", ProblemUse.serializer(), ProblemUse.KP),
            difficulty = enumOf(path, fields, "difficulty", Difficulty.serializer(), Difficulty.MEDIUM),
            question = unescape(parts.getValue("")),
            solution = unescape(parts[SOLUTION].orEmpty()),
            keyPoints = keyPoints(path, parts[KEY_POINTS].orEmpty()),
            origin = fields["origin"].orEmpty(),
        )
    }

    private fun extensionOf(kind: FigureKind): String = if (kind == FigureKind.DRAWN) "svg" else "html"

    private fun readFigure(id: String, kind: FigureKind, code: String, aboutPath: String, about: String): CourseFigure {
        val (fields, caption) = splitFrontMatter(aboutPath, about, setOf("height"))
        val height = fields["height"]?.let { it.toIntOrNull() ?: fail("$aboutPath: 'height' must be a whole number") } ?: DEFAULT_HEIGHT
        return CourseFigure(id, kind, caption.removeSuffix("\n"), height, code.removeSuffix("\n"))
    }

    /** One point per "- ". Its further lines are indented by two spaces. */
    private fun keyPoints(path: String, text: String): List<String> {
        val points = ArrayList<String>()
        var emptyLines = 0
        for (line in text.split("\n")) {
            when {
                line.startsWith("- ") -> { points += line.drop(2); emptyLines = 0 }
                line.isEmpty() -> emptyLines++
                line.startsWith("  ") && points.isNotEmpty() -> {
                    points[points.lastIndex] += "\n".repeat(emptyLines + 1) + line.drop(2)
                    emptyLines = 0
                }
                else -> fail("$path: under '## $KEY_POINTS' every point starts with '- ', and its further lines with two spaces")
            }
        }
        return points
    }

    /** The text before the first heading has the key "". */
    private fun sections(path: String, body: String, allowed: Set<String>): Map<String, String> {
        val headings = HEADING.findAll(body).filter { it.groupValues[1].isEmpty() }.toList()
        val parts = LinkedHashMap<String, String>()
        parts[""] = body.substring(0, headings.firstOrNull()?.range?.first ?: body.length)
            .let { if (headings.isEmpty()) it.removeSuffix("\n") else it.removeSuffix("\n").removeSuffix("\n") }
        headings.forEachIndexed { i, heading ->
            val name = heading.groupValues[2]
            if (name !in allowed || name in parts) fail("$path: '## $name' can't be here. Write '\\## $name' if it is part of the text")
            val isLast = i == headings.lastIndex
            val end = if (isLast) body.length else headings[i + 1].range.first
            val text = body.substring(heading.range.last + 1, end).removePrefix("\n").removePrefix("\n").removeSuffix("\n")
            parts[name] = if (isLast) text else text.removeSuffix("\n")
        }
        return parts
    }

    private fun escape(text: String): String = HEADING.replace(text) { "\\" + it.value }

    private fun unescape(text: String): String = HEADING.replace(text) { it.value.removePrefix("\\") }

    private fun frontMatter(vararg fields: Pair<String, String>): String =
        fields.joinToString("\n", "---\n", "\n---\n\n") { (key, value) -> "$key: $value" }

    private fun splitFrontMatter(path: String, raw: String, known: Set<String>): Pair<Map<String, String>, String> {
        val end = if (raw.startsWith("---\n")) raw.indexOf("\n---\n", 3) else -1
        if (end < 0) fail("$path must start with a block of fields between two '---' lines")
        val fields = raw.substring(3, end).lines().filter { it.isNotBlank() }.associate { line ->
            val key = line.substringBefore(':').trim()
            if (':' !in line || key !in known) fail("$path: unknown field '$key' (can have: ${known.joinToString()})")
            val value = line.substringAfter(':').trim()
            key to if (value.startsWith('"')) unquote(path, key, value) else value
        }
        return fields to raw.substring(end + 5).removePrefix("\n")
    }

    private fun quote(text: String): String = JsonPrimitive(text).toString()

    private fun unquote(path: String, key: String, value: String): String =
        runCatching { Json.parseToJsonElement(value).jsonPrimitive.content }.getOrNull()
            ?: fail("$path: '$key' has a quoted text that isn't closed or escaped well")

    private fun <T> nameOf(serializer: KSerializer<T>, value: T): String =
        Json.encodeToJsonElement(serializer, value).jsonPrimitive.content

    private fun <T : Any> enumOf(path: String, fields: Map<String, String>, key: String, serializer: KSerializer<T>, default: T?): T {
        val raw = fields[key] ?: return default ?: fail("$path: '$key' is missing")
        val names = (0 until serializer.descriptor.elementsCount).map(serializer.descriptor::getElementName)
        if (raw !in names) fail("$path: '$key' must be one of ${names.joinToString()}, not '$raw'")
        return Json.decodeFromJsonElement(serializer, JsonPrimitive(raw))
    }

    private fun <T> toJson(serializer: KSerializer<T>, value: T): String = FileJson.encodeToString(serializer, value) + "\n"

    private fun <T> fromJson(path: String, files: Map<String, String>, serializer: KSerializer<T>): T = try {
        FileJson.decodeFromString(serializer, files[path] ?: fail("$path is missing"))
    } catch (e: IllegalArgumentException) {
        fail("$path: ${e.message}")
    }

    /** Ids become file names, so a bad one must never get that far. */
    fun checkId(id: String, what: String): String {
        if (!CourseValidator.isValidId(id)) fail("Invalid $what id '${id.take(100)}': use lowercase words joined by '-'")
        return id
    }

    private fun repeated(ids: List<String>): String? = ids.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.key
}
