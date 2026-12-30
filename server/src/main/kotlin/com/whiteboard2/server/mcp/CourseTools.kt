package com.whiteboard2.server.mcp

import com.whiteboard2.course.COURSE_CONTENT_TYPE
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseJson
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.CourseMeta
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.Difficulty
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemUse
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.chapterSourceId
import com.whiteboard2.course.figureIdsIn
import com.whiteboard2.course.figureMark
import com.whiteboard2.course.figureRef
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.server.course.CourseItem
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.course.ItemCheck
import com.whiteboard2.server.course.PublishedInfo
import com.whiteboard2.server.course.VaultCourses
import com.whiteboard2.server.course.figureUses
import com.whiteboard2.server.course.items
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.synccore.SyncException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.text.Normalizer
import java.util.UUID

private const val GUIDE_RESOURCE = "/course/GUIDE.md"
/** Only keeps a broken client from filling the disk. A page may be as long as it needs to be. */
private const val MAX_TEXT = 500_000
private const val MAX_SHORT_TEXT = 500
private const val MAX_LIST = 200

internal val courseReadOnly = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)
internal val courseWrite = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true)
private val courseDelete = ToolAnnotations(readOnlyHint = false, destructiveHint = true, idempotentHint = true)

/** Tools to write, verify and publish a course, and to check the student's handwritten work. */
fun Server.registerCourseTools(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    store: CourseStore,
) {
    registerCourseDraftTools(vaultId, mirrorAccess, renderer, store)
    registerCourseFigureTools(vaultId, store)
    registerCourseDeleteTools(vaultId, renderer, store)
    registerCourseVerifyTools(vaultId, store)
    registerCoursePublishTool(vaultId, mirrorAccess, renderer, store)
    registerCourseUnpublishTool(vaultId, mirrorAccess, renderer, store)
    registerCourseWorkTools(vaultId, mirrorAccess, renderer, store)
}

// ---------------------------------------------------------------------------------------
// Writing the draft
// ---------------------------------------------------------------------------------------

private fun Server.registerCourseDraftTools(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    store: CourseStore,
) {
    addTool(
        name = "course_guide",
        description = "Read the guide for making courses and checking the student's work: the flow, how to write a kp, " +
            "the kinds of problems, how to verify and how to judge an answer. ALWAYS call this first, before any other " +
            "course_* tool, when you make, change, verify or check a course.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        toolAnnotations = courseReadOnly,
    ) {
        courseCall {
            val guide = CourseStore::class.java.getResourceAsStream(GUIDE_RESOURCE)
                ?.use { it.readBytes().decodeToString() }
                ?: throw IllegalStateException("The course guide is missing from this server")
            CallToolResult(content = listOf(TextContent(guide)))
        }
    }

    addTool(
        name = "course_create",
        description = "Create a course that teaches one book, or update its title, level, goal or book. A course belongs to " +
            "one notebook. Calling it again with the same id (or the same title) updates that course and keeps its " +
            "chapters. Call course_guide and course_list first.",
        inputSchema = schema("title", "level") {
            string("title", "Course title, usually the book's title")
            enum("level", "Default level of the chapters", CourseLevel.serializer())
            string("notebook", "Notebook id or name. If missing, a new notebook with the course title is created")
            string("goal", "What the student wants, such as 'Learn this book'")
            string("book_source", "SHA-256 or filename of the book PDF in that notebook. Defaults to its only PDF")
            string("id", "Course id: lowercase words joined by '-'. Defaults to a slug of the title")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val title = args.reqText("title", MAX_SHORT_TEXT).trim()
            val level = args.reqEnum("level", CourseLevel.serializer())
            val notebookOpt = args.optString("notebook")
            val bookOpt = args.optString("book_source")
            val id = args.optString("id") ?: slug(title)
            require(CourseValidator.isValidId(id)) { "Invalid course id: use lowercase words joined by '-', at most 80 characters" }

            store.withVault(vaultId) { courses ->
                val old = courses.find(id)
                val notebooks = renderer.readManifest(vaultId).notebooks
                val current = old?.let { o -> notebooks.firstOrNull { it.id == o.notebookId } }
                val asked = notebookOpt?.let { opt ->
                    notebooks.firstOrNull { it.id == opt }
                        ?: notebooks.firstOrNull { it.name.equals(opt, ignoreCase = true) }
                        ?: throw IllegalArgumentException("Notebook not found: $opt")
                }
                if (asked != null && current != null && asked.id != current.id) {
                    val published = courses.chapters(id).any { liveChapter(current, id, it.id) != null }
                    require(!published) {
                        "Course '$id' already has published chapters in notebook '${current.name}', so it can't move"
                    }
                }
                val existing = asked ?: current
                val book = existing?.let { findBook(it, bookOpt, old?.bookSha256.orEmpty()) }.orEmpty()
                require(existing != null || bookOpt == null) {
                    "book_source needs a notebook that already holds the PDF: pass notebook too"
                }
                val notebookId = existing?.id ?: mirrorAccess.appendCreateNotebookSourceOp(
                    vaultId, "nb-${UUID.randomUUID()}", title, DEFAULT_NOTEBOOK_COLOR,
                ).notebookId
                val meta = CourseMeta(
                    id = id,
                    title = title,
                    goal = args.optText("goal", MAX_SHORT_TEXT * 4) ?: old?.goal.orEmpty(),
                    level = level,
                    notebookId = notebookId,
                    bookSha256 = book,
                )
                courses.saveCourse(meta)
                jsonResult {
                    put("course", CourseJson.encodeToJsonElement(CourseMeta.serializer(), meta))
                    put("created", old == null)
                    put("notebook_name", existing?.name ?: title)
                    put(
                        "next",
                        if (book.isBlank()) {
                            "The notebook has no book PDF. Attach it with wb_add_source and call course_create again, " +
                                "or go on with course_put_chapter if there is no book."
                        } else {
                            "Read a whole chapter with wb_read_source_pages, plan its kps, then call course_put_chapter."
                        },
                    )
                }
            }
        }
    }

    addTool(
        name = "course_list",
        description = "List the courses with their notebook and how many chapters are written and published.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        toolAnnotations = courseReadOnly,
    ) {
        courseCall {
            store.withVault(vaultId) { courses ->
                val notebooks = renderer.readManifest(vaultId).notebooks
                val all = courses.list()
                jsonResult {
                    putJsonArray("courses") {
                        for (course in all) {
                            val chapters = courses.chapters(course.id)
                            val notebook = notebooks.firstOrNull { it.id == course.notebookId }
                            addObject {
                                put("id", course.id)
                                put("title", course.title)
                                put("level", nameOf(CourseLevel.serializer(), course.level))
                                put("goal", course.goal)
                                put("notebook_id", course.notebookId)
                                put("notebook_name", notebook?.name ?: "(deleted)")
                                put("chapters", chapters.size)
                                put("published", chapters.count { liveChapter(notebook, course.id, it.id) != null })
                            }
                        }
                    }
                    put("next", if (all.isEmpty()) "Create one with course_create." else "Call course_get to see one course.")
                }
            }
        }
    }

    addTool(
        name = "course_get",
        description = "Read a draft course. With only 'course': an outline with counts, unverified items and whether each " +
            "chapter is 'draft' (never published), 'published' or 'changed' since publishing. With 'chapter': all its kps, " +
            "problems and figures, WITH solutions and code. With 'kp' too: only that kp with its problems and figures. Don't call it with a chapter " +
            "while you are verifying, because it shows the solutions.",
        inputSchema = schema("course") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("kp", "Kp id, needs 'chapter'")
        },
        toolAnnotations = courseReadOnly,
    ) { req ->
        courseCall {
            val args = req.arguments
            val courseId = args.reqString("course")
            val chapterId = args.optString("chapter")
            val kpId = args.optString("kp")
            require(kpId == null || chapterId != null) { "'kp' needs 'chapter' too" }
            store.withVault(vaultId) { courses ->
                val course = courses.course(courseId)
                val notebook = renderer.readManifest(vaultId).notebooks.firstOrNull { it.id == course.notebookId }
                if (chapterId == null) {
                    val chapters = courses.chapters(courseId)
                    jsonResult {
                        put("course", CourseJson.encodeToJsonElement(CourseMeta.serializer(), course))
                        putJsonArray("chapters") {
                            for (chapter in chapters) addObject { chapterSummary(courses, notebook, chapter) }
                        }
                        put(
                            "next",
                            if (chapters.isEmpty()) "Add a chapter with course_put_chapter." else "Pass 'chapter' to read one in full.",
                        )
                    }
                } else {
                    val chapter = courses.chapter(courseId, chapterId)
                    val shown = if (kpId == null) {
                        chapter
                    } else {
                        val kp = chapter.kp(kpId)
                        val problems = chapter.problems.filter { it.kpId == kpId }
                        val shownFigures = kp.steps.flatMap { listOf(it.text, it.solution) } + problems.flatMap { listOf(it.question, it.solution) }
                        val figureIds = shownFigures.flatMap(::figureIdsIn).toSet()
                        chapter.copy(kps = listOf(kp), problems = problems, figures = chapter.figures.filter { it.id in figureIds })
                    }
                    val state = courses.state(courseId, chapterId)
                    jsonResult {
                        put("status", status(notebook, chapter))
                        put("chapter", CourseJson.encodeToJsonElement(CourseChapter.serializer(), shown))
                        putStrings("unverified", shown.items().filterNot(state::isVerified).map { it.id })
                        put("next", "Change items with course_put_kp or course_put_problems under the same id, then course_validate.")
                    }
                }
            }
        }
    }

    addTool(
        name = "course_put_chapter",
        description = "Create a chapter or change its metadata. Its kps, problems and figures are kept. Optional fields you leave out " +
            "keep their value. A chapter becomes one note on the tablet.",
        inputSchema = schema("course", "id", "title", "order") {
            string("course", "Course id")
            string("id", "Chapter id: lowercase words joined by '-'")
            string("title", "Chapter title")
            integer("order", "Position in the course, from 0")
            enum("level", "Defaults to the course level", CourseLevel.serializer())
            boolean("missing_semester", "True when it teaches something the book assumes but doesn't cover (default false)")
            string("book_pages", "Pages in the book, such as '55-80'")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val courseId = args.reqString("course")
            val id = args.reqId("id")
            store.withVault(vaultId) { courses ->
                val course = courses.course(courseId)
                val old = courses.findChapter(courseId, id)
                val order = args.reqInt("order")
                require(order >= 0) { "'order' must be 0 or more" }
                val chapter = CourseChapter(
                    courseId = courseId,
                    id = id,
                    title = args.reqText("title", MAX_SHORT_TEXT).trim(),
                    order = order,
                    level = args.optEnum("level", CourseLevel.serializer()) ?: old?.level ?: course.level,
                    missingSemester = args.optBool("missing_semester") ?: old?.missingSemester ?: false,
                    bookPages = args.optText("book_pages", MAX_SHORT_TEXT) ?: old?.bookPages.orEmpty(),
                    kps = old?.kps.orEmpty(),
                    problems = old?.problems.orEmpty(),
                    figures = old?.figures.orEmpty(),
                )
                courses.saveChapter(chapter)
                jsonResult {
                    put("chapter", id)
                    put("created", old == null)
                    put("kps", chapter.kps.size)
                    put("problems", chapter.problems.size)
                    put("next", if (chapter.kps.isEmpty()) "Add the kps with course_put_kp." else "Call course_validate.")
                }
            }
        }
    }

    addTool(
        name = "course_put_kp",
        description = "Create or change one kp (knowledge point): an ordered list of steps. Each step is a page that " +
            "scrolls, as long as it needs to be, and the student swipes from one to the next. 'steps' replaces the " +
            "whole list, and is required for a new kp: pass [] to add the pages one at a time with course_put_step. Optional fields you leave out keep their value. Text is Markdown with " +
            "\$...\$ and \$\$...\$\$ math. Changing an example clears its verification.",
        inputSchema = schema("course", "chapter", "id", "title") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("id", "Kp id: lowercase words joined by '-', unique in the course")
            string("title", "Short title")
            strings("needs", "Ids of the kps that must be known first, in any chapter of the course. Direct needs only")
            string("book_pages", "Pages in the book, such as '55-58'")
            putJsonObject("steps") {
                put("type", "array")
                put("description", "The pages in reading order. Mix them: read, example, problem, read, ...")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") { stepFields() }
                    put("required", stringArray(listOf("id", "kind")))
                }
            }
            integer("order", "Position in the chapter, from 0. Defaults to its present place, or last when new")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val id = args.reqId("id")
            require(id != QUIZ_SCOPE) { "A kp can't have the id '$QUIZ_SCOPE'" }
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val at = chapter.kps.indexOfFirst { it.id == id }
                val old = chapter.kps.getOrNull(at)
                val steps = args.optSteps("steps") ?: old?.steps
                    ?: throw IllegalArgumentException("'steps' is required for a new kp. Pass [] to add them with course_put_step.")
                val kp = CourseKp(
                    id = id,
                    title = args.reqText("title", MAX_SHORT_TEXT).trim(),
                    needs = args.optStrings("needs")?.distinct() ?: old?.needs.orEmpty(),
                    bookPages = args.optText("book_pages", MAX_SHORT_TEXT) ?: old?.bookPages.orEmpty(),
                    steps = steps,
                )
                val rest = chapter.kps.filter { it.id != id }
                val position = (args.optInt("order") ?: if (at >= 0) at else rest.size).coerceIn(0, rest.size)
                val updated = chapter.copy(kps = rest.take(position) + kp + rest.drop(position))
                courses.saveChapter(updated)
                jsonResult {
                    put("kp", id)
                    put("created", old == null)
                    putStrings("kp_order", updated.kps.map { it.id })
                    putStrings("steps", kp.steps.map { it.id })
                    put("problems", updated.problems.count { it.kpId == id })
                    put(
                        "next",
                        if (kp.steps.isEmpty()) "Add its pages with course_put_step."
                        else "Add its problems with course_put_problems: 4 with use=kp and at least 2 with use=review.",
                    )
                }
            }
        }
    }

    addTool(
        name = "course_put_step",
        description = "Create or replace one step (page) of a kp, so that a long kp can be written page by page. An existing " +
            "step keeps its place unless you pass 'after'. A new step goes last. Optional fields you leave out keep their " +
            "value. Changing an example clears its verification.",
        inputSchema = schema("course", "chapter", "kp", "id", "kind") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("kp", "Kp id")
            stepFields()
            string("after", "Id of the step to put it after, or 'start' to make it the first")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val after = args.optString("after")
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val kp = chapter.kp(args.reqString("kp"))
                val at = kp.steps.indexOfFirst { it.id == args.optString("id") }
                val step = parseStep(args, kp.steps.getOrNull(at))
                val rest = kp.steps.filter { it.id != step.id }
                val position = when {
                    after == null -> if (at >= 0) at else rest.size
                    after == "start" -> 0
                    else -> rest.indexOfFirst { it.id == after } + 1
                }
                require(after == null || after == "start" || position > 0) {
                    "'after' must be 'start' or another step of this kp: ${rest.joinToString { it.id }.ifEmpty { "it has none" }}"
                }
                val steps = rest.take(position) + step + rest.drop(position)
                courses.saveChapter(chapter.copy(kps = chapter.kps.map { if (it.id == kp.id) it.copy(steps = steps) else it }))
                jsonResult {
                    put("step", step.id)
                    put("created", at < 0)
                    putStrings("steps", steps.map { it.id })
                    put("next", "Add the next page, or add the problems with course_put_problems. Then call course_validate.")
                }
            }
        }
    }

    addTool(
        name = "course_put_problems",
        description = "Create or replace problems by id, many at once. All or nothing: one bad problem and none is saved. " +
            "Text is Markdown with \$...\$ and \$\$...\$\$ math. Changing a question, solution or key point clears that " +
            "problem's verification.",
        inputSchema = schema("course", "chapter", "problems") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            putJsonObject("problems") {
                put("type", "array")
                put("description", "The problems to save")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        string("id", "Problem id: lowercase words joined by '-', unique in the course")
                        string("kp_id", "The kp in this chapter that it tests")
                        enum("kind", "do = calculate, why = explain, break = remove a condition, connect = link ideas, prove = write a proof", ProblemKind.serializer())
                        enum("use", "kp = shown in the kp, review = kept unseen for later, quiz = only in the chapter quiz", ProblemUse.serializer())
                        enum("difficulty", "How hard it is", Difficulty.serializer())
                        string("question", "Must not give away the answer")
                        string("solution", "Complete and correct. Hidden until the student's work is checked")
                        strings("key_points", "What a correct answer must contain. Required unless kind is 'do'")
                        string("origin", "Where it comes from, such as 'Exercise 4.2, p. 61'. Leave out when you made it")
                    }
                    put(
                        "required",
                        stringArray(listOf("id", "kp_id", "kind", "use", "difficulty", "question", "solution", "key_points")),
                    )
                }
            }
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val raw = args.reqObjects("problems")
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val oldById = chapter.problems.associateBy { it.id }
                val kpIds = chapter.kps.map { it.id }.toSet()
                val incoming = LinkedHashMap<String, CourseProblem>()
                raw.forEachIndexed { i, obj ->
                    try {
                        val problem = parseProblem(obj, oldById)
                        require(problem.kpId in kpIds) {
                            "kp_id '${problem.kpId}' isn't a kp in this chapter (has: ${kpIds.joinToString().ifEmpty { "none" }})"
                        }
                        require(incoming.put(problem.id, problem) == null) { "id '${problem.id}' is used twice in this call" }
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException("problems[$i]: ${e.message}. Nothing was saved.")
                    }
                }
                val updated = chapter.copy(
                    problems = chapter.problems.map { incoming[it.id] ?: it } + incoming.values.filter { it.id !in oldById },
                )
                courses.saveChapter(updated)
                jsonResult {
                    put("saved", incoming.size)
                    put("created", incoming.keys.count { it !in oldById })
                    putJsonObject("kps") {
                        for (kpId in incoming.values.map { it.kpId }.distinct()) {
                            putJsonObject(kpId) { useCounts(updated.problems.filter { it.kpId == kpId }) }
                        }
                    }
                    put("quiz_total", updated.quizProblems.size)
                    put("next", "When every kp and the quiz have their problems, call course_validate.")
                }
            }
        }
    }

    addTool(
        name = "course_delete_item",
        description = "Delete one kp, step, problem or figure from the draft. Give exactly one of them. Deleting a " +
            "kp also deletes its problems. Deleting a problem also removes the step that shows it, but deleting a problem " +
            "step only takes the problem off its place. Figures stay when the text that shows them goes. The tablet keeps the published version until you publish again.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("kp", "Kp id to delete, with its problems")
            string("step", "Step id to delete")
            string("problem", "Problem id to delete")
            string("figure", "Figure id to delete. Take its ![[id]] line out of the texts too")
        },
        toolAnnotations = courseDelete,
    ) { req ->
        courseCall {
            val args = req.arguments
            val kpId = args.optString("kp")
            val stepId = args.optString("step")
            val problemId = args.optString("problem")
            val figureId = args.optString("figure")
            require(listOfNotNull(kpId, stepId, problemId, figureId).size == 1) { "Give exactly one of 'kp', 'step', 'problem' or 'figure'" }
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val (gone, kept) = chapter.problems.partition { if (kpId != null) it.kpId == kpId else it.id == problemId }
                val goneIds = gone.map { it.id }.toSet()
                val updated = chapter.copy(
                    kps = chapter.kps.filter { it.id != kpId }.map { kp ->
                        kp.copy(
                            steps = kp.steps.filterNot { it.id == stepId || (it.kind == StepKind.PROBLEM && it.id in goneIds) },
                        )
                    },
                    problems = kept,
                    figures = chapter.figures.filter { it.id != figureId },
                )
                val stillShown = figureId?.let { id -> updated.figureUses(id).map { it.place } }.orEmpty()
                if (updated != chapter) courses.saveChapter(updated)
                jsonResult {
                    put("deleted_kps", chapter.kps.size - updated.kps.size)
                    put("deleted_steps", chapter.kps.sumOf { it.steps.size } - updated.kps.sumOf { it.steps.size })
                    put("deleted_problems", chapter.problems.size - updated.problems.size)
                    put("deleted_figures", chapter.figures.size - updated.figures.size)
                    if (stillShown.isNotEmpty()) putStrings("still_shown_in", stillShown)
                    put(
                        "next",
                        when {
                            updated == chapter -> "Nothing had that id, so nothing changed."
                            stillShown.isNotEmpty() -> "Remove the line ${figureMark(figureId!!)} from the texts in 'still_shown_in', then call course_validate."
                            else -> "Call course_validate."
                        },
                    )
                }
            }
        }
    }

    addTool(
        name = "course_validate",
        description = "Check the form of a draft chapter: ids, needs, problem counts, key points and math syntax. Errors block " +
            "publishing, warnings don't. It can't tell whether the math is right, so it also lists the items that you " +
            "still have to verify by solving them.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
        },
        toolAnnotations = courseReadOnly,
    ) { req ->
        courseCall {
            val args = req.arguments
            store.withVault(vaultId) { courses ->
                val review = review(courses, args.reqString("course"), args.reqString("chapter"))
                jsonResult {
                    put("valid", review.errors.isEmpty())
                    reviewFields(review)
                    put(
                        "next",
                        when {
                            review.errors.isNotEmpty() -> "Fix every error, then call course_validate again."
                            review.unverified.isNotEmpty() -> "Verify the items: call course_next_unverified."
                            else -> "Ready. Call course_publish."
                        },
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Verifying without seeing the solution
// ---------------------------------------------------------------------------------------

private fun Server.registerCourseVerifyTools(vaultId: String, store: CourseStore) {
    addTool(
        name = "course_next_unverified",
        description = "Get the next items to verify: questions without their solutions, and figures. Solve each question " +
            "yourself from the start, and look at each figure as a stranger would. Then send your answer with " +
            "course_submit_answer. A drawn figure comes as two images, light and dark. An interactive one comes as code, " +
            "because the server can't run it. Repeat until 'remaining' is 0.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            integer("limit", "How many items, 1 to 20 (default 4). Fewer come back when they have many images")
        },
        toolAnnotations = courseReadOnly,
    ) { req ->
        courseCall {
            val args = req.arguments
            val limit = (args.optInt("limit") ?: 4).coerceIn(1, 20)
            val (chapter, open) = store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val state = courses.state(chapter.courseId, chapter.id)
                chapter to chapter.items().filterNot(state::isVerified)
            }
            val shown = chapter.withFigures(open.take(limit))
            jsonWithImages(shown.images) {
                put("items", JsonArray(shown.items))
                put("remaining", open.size)
                shown.images.putEntries(this)
                put(
                    "next",
                    if (open.isEmpty()) {
                        "Everything is verified. Call course_validate, then course_publish."
                    } else {
                        "Solve each question yourself, and say for each figure what you see and what you checked: labels, points, " +
                            "overlaps, cut-off parts, and both themes. Then call course_submit_answer for each item."
                    },
                )
            }
        }
    }

    addTool(
        name = "course_submit_answer",
        description = "Save your own full answer to a question from course_next_unverified. Only then does it return the stored " +
            "solution and key points, so that you can compare them. Solve the question before you call this. For a figure, " +
            "the answer is what you see in it and what you checked.",
        inputSchema = schema("course", "chapter", "item", "answer") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("item", "Item id: a problem id, 'example:<step id>' or 'figure:<figure id>'")
            string("answer", "Your full answer with the steps, in Markdown. For a figure: what you see and what you checked")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val answer = args.reqText("answer")
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val item = chapter.item(args.reqString("item"))
                val state = courses.state(chapter.courseId, chapter.id)
                val check = ItemCheck(
                    contentHash = item.contentHash,
                    answer = answer,
                    verified = state.isVerified(item),
                    updatedAt = store.clock(),
                )
                courses.saveState(chapter.courseId, chapter.id, state.copy(items = state.items + (item.id to check)))
                if (item.kind == CourseItem.FIGURE) {
                    return@withVault jsonResult {
                        put("item", item.id)
                        put("caption", item.question)
                        put(
                            "next",
                            "Compare what you saw with the caption and with the texts that show the figure. Is it right, readable " +
                                "in light and dark, and does it say what they say? Then call course_confirm with agrees=true, or " +
                                "agrees=false if anything is wrong or unclear. If you only read its code, say so in 'note'.",
                        )
                    }
                }
                jsonResult {
                    put("item", item.id)
                    put("question", item.question)
                    put("solution", item.solution)
                    putStrings("key_points", item.keyPoints)
                    put(
                        "next",
                        "Compare honestly: same result, every step valid, every key point needed. Then call course_confirm " +
                            "with agrees=true, or agrees=false if anything is wrong or unclear.",
                    )
                }
            }
        }
    }

    addTool(
        name = "course_confirm",
        description = "Say whether your submitted answer and the stored solution agree. agrees=true marks the item verified. " +
            "For a figure: whether it shows what its caption and texts say. " +
            "agrees=false leaves it unverified: fix the item, then solve it again. Needs course_submit_answer first, for the " +
            "item's present content.",
        inputSchema = schema("course", "chapter", "item", "agrees") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("item", "Item id: a problem id, 'example:<step id>' or 'figure:<figure id>'")
            boolean("agrees", "True only when both are correct and match")
            string("note", "What differed, what you were unsure about, or that you never saw a figure run")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val agrees = args.optBool("agrees") ?: throw IllegalArgumentException("Missing required parameter 'agrees'")
            store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val item = chapter.item(args.reqString("item"))
                val state = courses.state(chapter.courseId, chapter.id)
                val check = state.checkOf(item) ?: throw IllegalArgumentException(
                    "No answer was submitted for the present content of '${item.id}'. Solve it and call course_submit_answer first.",
                )
                require(!agrees || !check.rejected) {
                    "You disagreed with '${item.id}' before. Solve it again and call course_submit_answer first."
                }
                val updated = check.copy(
                    verified = agrees,
                    rejected = !agrees,
                    note = args.optText("note", MAX_TEXT).orEmpty(),
                    updatedAt = store.clock(),
                )
                val saved = state.copy(items = state.items + (item.id to updated))
                courses.saveState(chapter.courseId, chapter.id, saved)
                val remaining = chapter.items().count { !saved.isVerified(it) }
                jsonResult {
                    put("item", item.id)
                    put("verified", agrees)
                    put("remaining", remaining)
                    put(
                        "next",
                        when {
                            !agrees -> "Find out which one is wrong. Fix the item with " +
                                when (item.kind) {
                                    CourseItem.FIGURE -> "course_put_figure"
                                    "example" -> "course_put_step"
                                    else -> "course_put_problems"
                                } +
                                " under the same id, then solve it again and call course_submit_answer."
                            remaining == 0 -> "Everything is verified. Call course_validate, then course_publish."
                            else -> "Call course_next_unverified for the next questions."
                        },
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Publishing
// ---------------------------------------------------------------------------------------

private fun Server.registerCoursePublishTool(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    store: CourseStore,
) {
    addTool(
        name = "course_publish",
        description = "Send a chapter to the student's tablet, where it appears by itself. Refused, with the exact list, while " +
            "the chapter has errors or unverified items. Publishing again replaces the earlier version and keeps the " +
            "student's work. Publishing unchanged content does nothing. 'unseen_figures' in the result lists the figures that " +
            "nobody has seen: tell the student which ones.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            // Drawn before the lock is taken, because drawing can be slow.
            val drawnProblems = store.withVault(vaultId) { it.chapter(args.reqString("course"), args.reqString("chapter")) }
                .figures.filter { it.kind == FigureKind.DRAWN }
                .associateWith { drawFigure(it).problems }
            store.withVault(vaultId) { courses ->
                val course = courses.course(args.reqString("course"))
                val chapter = courses.chapter(course.id, args.reqString("chapter"))
                val review = review(courses, course.id, chapter.id)
                if (review.errors.isNotEmpty() || review.unverified.isNotEmpty()) {
                    return@withVault jsonResult(isError = true) {
                        put("published", false)
                        reviewFields(review)
                        put(
                            "next",
                            if (review.errors.isNotEmpty()) "Fix every error and call course_validate."
                            else "Verify the items with course_next_unverified, then publish again.",
                        )
                    }
                }
                val notebook = renderer.readManifest(vaultId).notebooks.firstOrNull { it.id == course.notebookId }
                    ?: throw IllegalStateException(
                        "The course's notebook doesn't exist any more. Call course_create with id '${course.id}' to give it another one.",
                    )
                val bytes = chapter.toJson().toByteArray()
                val sha256 = sha256Hex(bytes)
                val unchanged = liveChapter(notebook, course.id, chapter.id)?.sha256 == sha256
                if (!unchanged) {
                    mirrorAccess.putBlobBytes(
                        mirrorAccess.getMirrorMeta(vaultId).tenantId, sha256, COURSE_CONTENT_TYPE, bytes,
                    )
                    mirrorAccess.appendAttachSourceOp(
                        vaultId = vaultId,
                        notebookId = notebook.id,
                        sha256 = sha256,
                        filename = chapter.title,
                        pageCount = 0,
                        kind = KIND_COURSE_CHAPTER,
                        externalSourceId = chapterSourceId(course.id, chapter.id),
                    )
                }
                val state = courses.state(course.id, chapter.id)
                if (!unchanged || state.published?.sha256 != sha256) {
                    courses.saveState(
                        course.id, chapter.id, state.copy(published = PublishedInfo(sha256, notebook.id, store.clock())),
                    )
                }
                val unseen = chapter.figures.mapNotNull { figure ->
                    val reasons = if (figure.kind == FigureKind.INTERACTIVE) listOf("interactive, so the server can't run it")
                    else drawnProblems[figure].orEmpty()
                    if (reasons.isEmpty()) null else figure to reasons
                }
                jsonResult {
                    put("published", true)
                    put("changed", !unchanged)
                    put("notebook_name", notebook.name)
                    put("sha256", sha256)
                    reviewFields(review)
                    putJsonArray("unseen_figures") {
                        for ((figure, reasons) in unseen) {
                            addObject {
                                put("id", figure.id)
                                put("kind", nameOf(FigureKind.serializer(), figure.kind))
                                putStrings("shown_in", chapter.figureUses(figure.id).map { it.place })
                                put("why", reasons.joinToString("; "))
                                state.items[figureRef(figure.id)]?.note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
                            }
                        }
                    }
                    put(
                        "next",
                        if (unchanged) "The tablet already has this version. Nothing was sent."
                        else "Tell the student what you published and what you were unsure about" +
                            (if (unseen.isEmpty()) "" else ", and which figures of 'unseen_figures' nobody has seen as the tablet shows them") +
                            ". Then do the next chapter.",
                    )
                }
            }
        }
    }
}

/**
 * Takes a chapter off the tablet. There is no op that removes a source, but a new blob under the same
 * id tombstones the older one on every device, whatever course kind it has. So an empty check takes
 * the chapter's place: no note has it as its result, and the chapter isn't listed any more.
 */
private fun Server.registerCourseUnpublishTool(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    store: CourseStore,
) {
    addTool(
        name = "course_unpublish",
        description = "Remove a published chapter from the course on the student's tablet. Nothing of the student is deleted: a " +
            "note of this chapter stays, with its handwriting, its results and the chapter's text, and says that the chapter " +
            "was removed from the course. The draft and its verification stay too, and publishing again restores the chapter. " +
            "Until then course_get_work can't check its notes. Only do it when the student asked for it. To correct a " +
            "chapter, publish it again instead.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
        },
        toolAnnotations = courseDelete,
    ) { req ->
        courseCall {
            val args = req.arguments
            store.withVault(vaultId) { courses ->
                val course = courses.course(args.reqString("course"))
                val chapter = courses.chapter(course.id, args.reqString("chapter"))
                val notebook = renderer.readManifest(vaultId).notebooks.firstOrNull { it.id == course.notebookId }
                val live = liveChapter(notebook, course.id, chapter.id)
                if (notebook != null && live != null) {
                    val sourceId = chapterSourceId(course.id, chapter.id)
                    val bytes = CourseCheck(
                        sectionId = "", chapterSourceId = sourceId, scopeId = "", results = emptyList(),
                        summary = "This chapter was unpublished.", checkedAt = store.clock(),
                    ).toJson().toByteArray()
                    val sha256 = sha256Hex(bytes)
                    mirrorAccess.putBlobBytes(mirrorAccess.getMirrorMeta(vaultId).tenantId, sha256, COURSE_CONTENT_TYPE, bytes)
                    mirrorAccess.appendAttachSourceOp(
                        vaultId = vaultId,
                        notebookId = notebook.id,
                        sha256 = sha256,
                        filename = "Unpublished: ${chapter.title}",
                        pageCount = 0,
                        kind = KIND_COURSE_CHECK,
                        externalSourceId = sourceId,
                    )
                }
                val state = courses.state(course.id, chapter.id)
                if (state.published != null) courses.saveState(course.id, chapter.id, state.copy(published = null))
                jsonResult {
                    put("unpublished", live != null)
                    put(
                        "next",
                        if (live == null) "This chapter wasn't published, so nothing changed."
                        else "The draft is still here. Publish it again with course_publish, or delete it with course_delete_chapter.",
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Deleting drafts
// ---------------------------------------------------------------------------------------

private fun Server.registerCourseDeleteTools(vaultId: String, renderer: Wb2Renderer, store: CourseStore) {
    addTool(
        name = "course_delete_chapter",
        description = "Delete a whole draft chapter with its kps, problems, figures and verification. This can't be undone, so " +
            "only do it when the student asked for it. Refused while the chapter is published: call course_unpublish first.",
        inputSchema = schema("course", "chapter") {
            string("course", "Course id")
            string("chapter", "Chapter id")
        },
        toolAnnotations = courseDelete,
    ) { req ->
        courseCall {
            val args = req.arguments
            store.withVault(vaultId) { courses ->
                val course = courses.course(args.reqString("course"))
                val chapterId = args.reqString("chapter")
                val chapter = courses.findChapter(course.id, chapterId)
                val notebook = renderer.readManifest(vaultId).notebooks.firstOrNull { it.id == course.notebookId }
                require(liveChapter(notebook, course.id, chapterId) == null) {
                    "Chapter '$chapterId' is published. Call course_unpublish first. Nothing was deleted."
                }
                courses.deleteChapter(course.id, chapterId)
                val gone = chapter?.kps.orEmpty().map { it.id }.toSet()
                val needing = courses.chapters(course.id).flatMap { it.kps }.filter { kp -> kp.needs.any { it in gone } }.map { it.id }
                jsonResult {
                    put("deleted", chapter != null)
                    if (needing.isNotEmpty()) putStrings("kps_that_needed_it", needing)
                    put(
                        "next",
                        when {
                            chapter == null -> "There was no such chapter, so nothing changed."
                            needing.isNotEmpty() -> "Fix 'needs' of the kps in 'kps_that_needed_it', then call course_validate."
                            else -> "Call course_get to see what is left."
                        },
                    )
                }
            }
        }
    }

    addTool(
        name = "course_delete",
        description = "Delete a whole course draft with every chapter. This can't be undone, so only do it when the student " +
            "asked for it. Refused while any of its chapters is published: call course_unpublish for each one first. The " +
            "notebook, its book and the student's notes stay.",
        inputSchema = schema("course") { string("course", "Course id") },
        toolAnnotations = courseDelete,
    ) { req ->
        courseCall {
            store.withVault(vaultId) { courses ->
                val course = courses.course(req.arguments.reqString("course"))
                val notebook = renderer.readManifest(vaultId).notebooks.firstOrNull { it.id == course.notebookId }
                val chapters = courses.chapters(course.id)
                val live = chapters.filter { liveChapter(notebook, course.id, it.id) != null }
                require(live.isEmpty()) {
                    "Course '${course.id}' has published chapters: ${live.joinToString { it.id }}. Call course_unpublish for each " +
                        "one first. Nothing was deleted."
                }
                courses.deleteCourse(course.id)
                jsonResult {
                    put("deleted", true)
                    put("deleted_chapters", chapters.size)
                    put("next", "The notebook and the student's notes are still there.")
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Course helpers
// ---------------------------------------------------------------------------------------

private class ChapterReview(val errors: List<String>, val warnings: List<String>, val unverified: List<String>)

private fun review(courses: VaultCourses, courseId: String, chapterId: String): ChapterReview {
    val chapter = courses.chapter(courseId, chapterId)
    val issues = CourseValidator.validate(chapter, courses.chapters(courseId).filter { it.id != chapterId })
    val state = courses.state(courseId, chapterId)
    val (errors, warnings) = issues.partition { it.isError }
    return ChapterReview(
        errors = errors.map { "${it.path}: ${it.message}" },
        warnings = warnings.map { "${it.path}: ${it.message}" },
        unverified = chapter.items().filterNot(state::isVerified).map { it.id },
    )
}

private fun JsonObjectBuilder.reviewFields(review: ChapterReview) {
    putStrings("errors", review.errors)
    putStrings("warnings", review.warnings)
    putStrings("unverified", review.unverified)
}

/** The chapter version that the tablet has now. */
internal fun liveChapter(notebook: Notebook?, courseId: String, chapterId: String): Source? =
    liveCourseSource(notebook, KIND_COURSE_CHAPTER, chapterSourceId(courseId, chapterId))

internal fun liveCourseSource(notebook: Notebook?, kind: String, externalSourceId: String): Source? =
    notebook?.sources?.lastOrNull { it.kind == kind && it.externalSourceId == externalSourceId }

private fun status(notebook: Notebook?, chapter: CourseChapter): String {
    val live = liveChapter(notebook, chapter.courseId, chapter.id) ?: return "draft"
    return if (live.sha256 == sha256Hex(chapter.toJson().toByteArray())) "published" else "changed"
}

private fun JsonObjectBuilder.chapterSummary(courses: VaultCourses, notebook: Notebook?, chapter: CourseChapter) {
    val state = courses.state(chapter.courseId, chapter.id)
    put("id", chapter.id)
    put("title", chapter.title)
    put("order", chapter.order)
    put("level", nameOf(CourseLevel.serializer(), chapter.level))
    if (chapter.missingSemester) put("missing_semester", true)
    if (chapter.bookPages.isNotBlank()) put("book_pages", chapter.bookPages)
    putStrings("kps", chapter.kps.map { it.id })
    put("steps", chapter.kps.sumOf { it.steps.size })
    putJsonObject("problems") { useCounts(chapter.problems) }
    putJsonArray("figures") {
        for (figure in chapter.figures) {
            addObject {
                put("id", figure.id)
                put("kind", nameOf(FigureKind.serializer(), figure.kind))
                put("caption", figure.caption)
            }
        }
    }
    put("unverified", chapter.items().count { !state.isVerified(it) })
    put("status", status(notebook, chapter))
}

private fun JsonObjectBuilder.useCounts(problems: List<CourseProblem>) {
    for (use in ProblemUse.entries) put(nameOf(ProblemUse.serializer(), use), problems.count { it.use == use })
}

internal fun CourseChapter.kp(kpId: String): CourseKp = kps.firstOrNull { it.id == kpId }
    ?: throw IllegalArgumentException("Kp not found: $kpId (chapter has: ${kps.joinToString { it.id }.ifEmpty { "none" }})")

private fun CourseChapter.item(itemId: String): CourseItem = items().firstOrNull { it.id == itemId }
    ?: throw IllegalArgumentException("Item not found: $itemId. Use a problem id, 'example:<step id>' or 'figure:<figure id>'.")

private fun findBook(notebook: Notebook, bookOpt: String?, oldSha256: String): String {
    val pdfs = notebook.pdfSources
    if (bookOpt != null) {
        return pdfs.firstOrNull { it.sha256.equals(bookOpt, ignoreCase = true) || it.name.equals(bookOpt, ignoreCase = true) }
            ?.sha256
            ?: throw IllegalArgumentException(
                "PDF not found in notebook '${notebook.name}': $bookOpt (has: ${pdfs.joinToString { it.name }.ifEmpty { "none" }})",
            )
    }
    if (pdfs.any { it.sha256 == oldSha256 }) return oldSha256
    require(pdfs.size <= 1) {
        "Notebook '${notebook.name}' has several PDFs, so pass book_source: ${pdfs.joinToString { it.name }}"
    }
    return pdfs.firstOrNull()?.sha256.orEmpty()
}

private fun parseProblem(obj: JsonObject, oldById: Map<String, CourseProblem>): CourseProblem {
    val id = obj.reqId("id")
    return CourseProblem(
        id = id,
        kpId = obj.reqString("kp_id"),
        kind = obj.reqEnum("kind", ProblemKind.serializer()),
        use = obj.reqEnum("use", ProblemUse.serializer()),
        difficulty = obj.reqEnum("difficulty", Difficulty.serializer()),
        question = obj.reqText("question"),
        solution = obj.reqText("solution"),
        keyPoints = obj.optStrings("key_points") ?: throw IllegalArgumentException("Missing required parameter 'key_points'"),
        origin = obj.optText("origin", MAX_SHORT_TEXT) ?: oldById[id]?.origin.orEmpty(),
    )
}

private fun JsonObjectBuilder.stepFields() {
    string("id", "Step id, like a file name: 'matrix-decomp-1'. Unique in the course. For a problem step, the id of the problem")
    enum(
        "kind",
        "read = a page to read, example = a worked example the student tries first, problem = one of the kp's problems " +
            "(use=kp) shown at this place",
        StepKind.serializer(),
    )
    string("title", "Page title. Needed for read and example")
    string("text", "The page, or the question of the example, in Markdown. Leave out for a problem step")
    string("solution", "Only for an example: every step and why it is allowed. Hidden until the student has tried it")
}

/** [old] gives the value of the fields that are left out. */
private fun parseStep(obj: JsonObject?, old: CourseStep? = null): CourseStep {
    val id = obj.reqId("id")
    val kind = obj.reqEnum("kind", StepKind.serializer())
    val step = CourseStep(
        id = id,
        kind = kind,
        title = (obj.optText("title", MAX_SHORT_TEXT) ?: old?.title.orEmpty()).trim(),
        text = obj.optText("text") ?: old?.text?.takeIf { kind != StepKind.PROBLEM }.orEmpty(),
        solution = obj.optText("solution") ?: old?.solution?.takeIf { kind == StepKind.EXAMPLE }.orEmpty(),
    )
    require(kind != StepKind.PROBLEM || step.text.isBlank()) {
        "step '$id': a problem step only names the problem. Write its text with course_put_problems"
    }
    require(kind == StepKind.EXAMPLE || step.solution.isBlank()) { "step '$id': only an example step has a solution" }
    return if (kind == StepKind.EXAMPLE) step else step.copy(solution = "", text = step.text.takeIf { kind == StepKind.READ }.orEmpty())
}

private fun JsonObject?.optSteps(key: String): List<CourseStep>? {
    val steps = optArray(key)?.mapIndexed { i, entry ->
        try {
            parseStep(entry as? JsonObject ?: throw IllegalArgumentException("must be an object"))
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$key[$i]: ${e.message}. Nothing was saved.")
        }
    } ?: return null
    val twice = steps.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
    require(twice.isEmpty()) { "$key: ${twice.joinToString()} is there twice. Nothing was saved." }
    return steps
}

private fun slug(title: String): String {
    val ascii = Normalizer.normalize(title, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()
    val slug = ascii.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trim('-')
    require(slug.isNotEmpty()) { "Can't make an id from this title, so pass 'id'" }
    return slug
}

// ---------------------------------------------------------------------------------------
// Tool plumbing
// ---------------------------------------------------------------------------------------

internal suspend inline fun courseCall(block: () -> CallToolResult): CallToolResult = toolCall {
    try {
        block()
    } catch (e: SyncException) {
        throw IllegalStateException(e.message)
    }
}

internal fun jsonResult(isError: Boolean = false, build: JsonObjectBuilder.() -> Unit): CallToolResult =
    CallToolResult(content = listOf(TextContent(buildJsonObject(build).toString())), isError = isError)

internal fun schema(vararg required: String, properties: JsonObjectBuilder.() -> Unit): ToolSchema =
    ToolSchema(properties = buildJsonObject(properties), required = required.toList())

internal fun JsonObjectBuilder.string(name: String, description: String) = property(name, "string", description)

internal fun JsonObjectBuilder.integer(name: String, description: String) = property(name, "integer", description)

internal fun JsonObjectBuilder.boolean(name: String, description: String) = property(name, "boolean", description)

private fun JsonObjectBuilder.property(name: String, type: String, description: String) {
    putJsonObject(name) {
        put("type", type)
        put("description", description)
    }
}

private fun JsonObjectBuilder.strings(name: String, description: String) {
    putJsonObject(name) {
        put("type", "array")
        put("description", description)
        putJsonObject("items") { put("type", "string") }
    }
}

internal fun JsonObjectBuilder.enum(name: String, description: String, serializer: KSerializer<*>) {
    putJsonObject(name) {
        put("type", "string")
        put("description", description)
        put("enum", stringArray(namesOf(serializer)))
    }
}

internal fun JsonObjectBuilder.putStrings(name: String, values: List<String>) {
    put(name, stringArray(values))
}

private fun stringArray(values: List<String>): JsonArray = buildJsonArray { values.forEach { add(it) } }

internal fun JsonArrayBuilder.addObject(build: JsonObjectBuilder.() -> Unit) {
    add(buildJsonObject(build))
}

private fun namesOf(serializer: KSerializer<*>): List<String> =
    (0 until serializer.descriptor.elementsCount).map(serializer.descriptor::getElementName)

internal fun <T> nameOf(serializer: KSerializer<T>, value: T): String =
    CourseJson.encodeToJsonElement(serializer, value).jsonPrimitive.content

internal fun <T : Any> JsonObject?.optEnum(key: String, serializer: KSerializer<T>): T? {
    val raw = optString(key) ?: return null
    val names = namesOf(serializer)
    require(raw in names) { "'$key' must be one of ${names.joinToString()}, not '${raw.take(40)}'" }
    return CourseJson.decodeFromJsonElement(serializer, JsonPrimitive(raw))
}

private fun <T : Any> JsonObject?.reqEnum(key: String, serializer: KSerializer<T>): T =
    optEnum(key, serializer) ?: throw IllegalArgumentException("Missing required parameter '$key'")

private fun JsonObject?.reqInt(key: String): Int =
    optInt(key) ?: throw IllegalArgumentException("'$key' is required and must be a whole number")

internal fun JsonObject?.reqId(key: String): String = reqString(key).also {
    require(CourseValidator.isValidId(it)) { "'$key' must be lowercase words joined by '-', at most 80 characters" }
}

/** Unlike [optString] this keeps a blank value, so that a field can be emptied. */
internal fun JsonObject?.optText(key: String, max: Int = MAX_TEXT): String? {
    val text = this?.get(key)?.jsonPrimitive?.contentOrNull ?: return null
    require(text.length <= max) { "'$key' has ${text.length} characters, more than the limit of $max" }
    return text
}

internal fun JsonObject?.reqText(key: String, max: Int = MAX_TEXT): String =
    optText(key, max)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing required parameter '$key'")

/** Some clients send a list as a JSON string. */
private fun JsonObject?.optArray(key: String): JsonArray? {
    val value = this?.get(key)?.takeIf { it !is JsonNull } ?: return null
    val array = when (value) {
        is JsonArray -> value
        is JsonPrimitive -> runCatching { CourseJson.parseToJsonElement(value.content).jsonArray }.getOrNull()
        is JsonObject -> null
    } ?: throw IllegalArgumentException("'$key' must be a list")
    require(array.size <= MAX_LIST) { "'$key' has ${array.size} entries, more than the limit of $MAX_LIST" }
    return array
}

private fun JsonObject?.optStrings(key: String): List<String>? = optArray(key)?.map { entry ->
    val text = (entry as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("'$key' must be a list of strings")
    require(text.length <= MAX_TEXT) { "an entry of '$key' is too long" }
    text
}

internal fun JsonObject?.reqObjects(key: String): List<JsonObject> {
    val array = optArray(key) ?: throw IllegalArgumentException("Missing required parameter '$key'")
    require(array.isNotEmpty()) { "'$key' is empty" }
    return array.map { it as? JsonObject ?: throw IllegalArgumentException("'$key' must be a list of objects") }
}
