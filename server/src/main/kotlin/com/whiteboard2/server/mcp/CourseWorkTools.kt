package com.whiteboard2.server.mcp

import com.whiteboard2.course.COURSE_CONTENT_TYPE
import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseJson
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.ProblemKind
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.course.QUIZ_SCOPE
import com.whiteboard2.course.StepKind
import com.whiteboard2.course.checkSourceId
import com.whiteboard2.course.exampleRef
import com.whiteboard2.course.figureIdsIn
import com.whiteboard2.course.figureRef
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.WbDocument
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.sync.MirrorAccess
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

private const val MAX_WORK_IMAGES = 12
private const val WORK_IMAGE_SCALE = 1.25
private const val MAX_FEEDBACK = 20_000

/** A course note, with the chapter version that the student is looking at. */
private class CourseNote(val notebook: Notebook, val section: SectionMeta, val chapter: CourseChapter) {
    val isQuiz: Boolean get() = section.tag == NoteTag.QUIZ

    fun problems(scopeId: String): List<CourseProblem> =
        if (isQuiz) chapter.quizProblems else chapter.kpProblems(scopeId)
}

/** One page of handwriting. Pages with the same problem and scratch are one attempt. */
private class WorkPage(val pageId: String, val number: Int, val problemId: String, val scratch: Int, val isBlank: Boolean)

private fun WbDocument.workPages(): List<WorkPage> = pages.mapIndexedNotNull { index, page ->
    if (page.problemId.isBlank()) return@mapIndexedNotNull null
    WorkPage(page.id, index + 1, page.problemId, page.scratch, page.strokes.isEmpty() && page.images.isEmpty())
}

internal fun Server.registerCourseWorkTools(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    store: CourseStore,
) {
    fun readBlob(sha256: String): String =
        mirrorAccess.resolveBlobFile(mirrorAccess.getMirrorMeta(vaultId).tenantId, sha256)?.readText()
            ?: throw IllegalStateException("Course content $sha256 is missing on the server. Publish the chapter again.")

    fun findNote(sectionOpt: String?): CourseNote {
        val manifest = renderer.readManifest(vaultId)
        val (notebook, section) = findCourseSection(manifest, sectionOpt)
        val source = liveCourseSource(notebook, KIND_COURSE_CHAPTER, section.courseRef)
            ?: throw IllegalStateException("The chapter of note '${section.name}' isn't published any more")
        return CourseNote(notebook, section, CourseChapter.fromJson(readBlob(source.sha256)))
    }

    fun previousCheck(note: CourseNote, scopeId: String): CourseCheck? =
        liveCourseSource(note.notebook, KIND_COURSE_CHECK, checkSourceId(note.section.id, scopeId))
            ?.let { CourseCheck.fromJson(readBlob(it.sha256)) }

    addTool(
        name = "course_get_work",
        description = "Get the student's handwritten work of one kp or one quiz, to check it: each question with its solution, " +
            "key points and every scratch (attempt), and the pages of the kp, then the scratch pages as images, then the figures that the questions show. At most $MAX_WORK_IMAGES images per " +
            "call: when 'images.missing' isn't empty, call again with 'cursor' before you judge. Read course_guide first, " +
            "then save your result with course_save_check. Don't tell the student a solution before you save the check.",
        inputSchema = schema {
            string("section", "Note id or name (default: the note open on the tablet). Must be a course note")
            string("kp", "Kp id. Needed for a chapter note, unless only one kp has scratch pages. Not used for a quiz")
            string("problem", "Only this problem and its pages")
            string("cursor", "The 'images.next_cursor' of the last call, to get the remaining images")
        },
        toolAnnotations = courseReadOnly,
    ) { req ->
        courseCall {
            val args = req.arguments
            val note = findNote(args.optString("section"))
            val doc = renderer.readDocument(vaultId, note.section.id)
            val pages = doc.workPages()
            val kpOpt = args.optString("kp")
            val scopeId = when {
                note.isQuiz -> QUIZ_SCOPE
                kpOpt != null -> note.chapter.kp(kpOpt).id
                else -> {
                    val kps = note.chapter.kps.filter { kp ->
                        val ids = note.problems(kp.id).map { it.id }.toSet()
                        pages.any { it.problemId in ids }
                    }
                    kps.singleOrNull()?.id ?: return@courseCall jsonResult {
                        noteFields(note)
                        putJsonArray("kps_with_work") {
                            for (kp in kps) {
                                val problems = note.problems(kp.id)
                                addObject {
                                    put("id", kp.id)
                                    put("title", kp.title)
                                    put("problems", problems.size)
                                    put("attempted", problems.count { p -> pages.any { it.problemId == p.id && !it.isBlank } })
                                    previousCheck(note, kp.id)?.let { put("checked_passed", it.passed) }
                                }
                            }
                        }
                        put(
                            "next",
                            if (kps.isEmpty()) "The student hasn't opened a scratch page for any problem in this note yet."
                            else "Several kps have work. Ask the student which one, or call again with 'kp'.",
                        )
                    }
                }
            }

            val problemOpt = args.optString("problem")
            val scopeProblems = note.problems(scopeId)
            val problems = if (problemOpt == null) scopeProblems else scopeProblems.filter { it.id == problemOpt }
            require(problemOpt == null || problems.isNotEmpty()) {
                "Problem not found: $problemOpt ($scopeId has: ${scopeProblems.joinToString { it.id }})"
            }
            val figureIds = problems.flatMap { figureIdsIn(it.question) }.distinct()
            val figures = figureIds.mapNotNull { id -> note.chapter.figures.firstOrNull { it.id == id } }
            val inked = problems.flatMap { p ->
                pages.filter { it.problemId == p.id && !it.isBlank }.sortedWith(compareBy({ it.scratch }, { it.number }))
            }
            val cursor = args.optString("cursor")
            // The images are all pages with ink, and after them the figures. A cursor names the first one to return.
            val drawnFigures = figures.filter { it.kind == FigureKind.DRAWN }
            val refs = inked.map { it.pageId } + drawnFigures.map { figureRef(it.id) }
            val start = if (cursor == null) 0 else refs.indexOf(cursor)
            require(start >= 0) { "The page of this cursor is gone. Call course_get_work again without 'cursor'." }
            val end = (start + MAX_WORK_IMAGES).coerceAtMost(refs.size)
            val shown = inked.drop(start).take(MAX_WORK_IMAGES)
            val missing = inked.drop(end)
            val shownFigures = drawnFigures.subList(
                (start - inked.size).coerceIn(0, drawnFigures.size), (end - inked.size).coerceIn(0, drawnFigures.size),
            )
            val missingFigures = drawnFigures.drop((end - inked.size).coerceAtLeast(0))
            val pictures = shownFigures.associate { it.id to drawFigure(it) }
            val figureImages = FigureImages()
            for ((id, picture) in pictures) picture.light?.let { figureImages.add(id, "light", it) }

            val rendered = if (shown.isEmpty()) emptyList() else renderer.renderPages(
                vaultId = vaultId,
                notebookOpt = note.notebook.id,
                sectionOpt = note.section.id,
                pageSpec = shown.joinToString(",") { it.number.toString() },
                theme = "light",
                scale = WORK_IMAGE_SCALE,
                format = "png",
                maxPages = MAX_WORK_IMAGES,
            )
            check(rendered.map { it.pageId } == shown.map { it.pageId }) {
                "The student changed the pages just now. Call course_get_work again."
            }

            val previous = previousCheck(note, scopeId)
            val text = buildJsonObject {
                noteFields(note)
                put("scope", scopeId)
                if (cursor == null) {
                    if (!note.isQuiz) {
                        val kp = note.chapter.kp(scopeId)
                        putJsonObject("kp") {
                            put("title", kp.title)
                            putJsonArray("steps") {
                                for (step in kp.steps.filter { it.kind != StepKind.PROBLEM }) {
                                    addObject {
                                        put("id", step.id)
                                        put("kind", nameOf(StepKind.serializer(), step.kind))
                                        put("title", step.title)
                                        put("text", step.text)
                                    }
                                }
                            }
                        }
                    }
                    putJsonArray("problems") {
                        for (problem in problems) {
                            addObject { problemWork(problem, note.isQuiz, pages.filter { it.problemId == problem.id }, previous) }
                        }
                    }
                    if (figures.isNotEmpty()) {
                        putJsonArray("figures") {
                            for (figure in figures) {
                                addObject {
                                    put("id", figure.id)
                                    put("kind", nameOf(FigureKind.serializer(), figure.kind))
                                    put("caption", figure.caption)
                                    putStrings("problems", problems.filter { figure.id in figureIdsIn(it.question) }.map { it.id })
                                }
                            }
                        }
                    }
                    if (previous != null) {
                        putJsonObject("previous_check") {
                            put("passed", previous.passed)
                            put("summary", previous.summary)
                            put("checked_at", previous.checkedAt)
                        }
                    }
                    val known = note.chapter.problems.map { it.id } + note.chapter.kps.flatMap { it.examples }.map { exampleRef(it.id) }
                    val unknown = pages.filter { it.problemId !in known }
                    if (unknown.isNotEmpty()) {
                        putJsonArray("pages_of_removed_problems") { unknown.forEach { addObject { pageFields(it) } } }
                    }
                }
                putJsonObject("images") {
                    put("total", refs.size)
                    putJsonArray("returned") { shown.forEach { addObject { pageFields(it) } } }
                    figureImages.putEntries(this, "figures")
                    putJsonArray("missing") {
                        missing.forEach { addObject { pageFields(it) } }
                        missingFigures.forEach { addObject { put("figure", it.id) } }
                    }
                    pictures.filterValues { it.problems.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { bad ->
                        putJsonObject("not_drawn") { bad.forEach { (id, picture) -> putStrings(id, picture.problems) } }
                    }
                    refs.getOrNull(end)?.let { put("next_cursor", it) }
                }
                put(
                    "next",
                    if (end < refs.size) {
                        "${refs.size - end} of ${refs.size} images aren't shown yet. Call course_get_work again with the same " +
                            "arguments and cursor='${refs[end]}' before you judge."
                    } else {
                        "Judge each problem on all of its scratches. Ask the student if you can't read something. Then call " +
                            "course_save_check with section='${note.section.id}', scope='$scopeId' and a result for every " +
                            "problem of the scope: ${scopeProblems.joinToString { it.id }}."
                    },
                )
            }
            val blocks = ArrayList<ContentBlock>()
            blocks += TextContent(text.toString())
            shown.zip(rendered).forEach { (page, image) ->
                blocks += TextContent("Problem ${page.problemId}, scratch ${page.scratch}, page ${page.number}:")
                blocks += ImageContent(data = Base64.encode(image.file.readBytes()), mimeType = image.mimeType)
            }
            blocks += figureImages.blocks
            CallToolResult(content = blocks)
        }
    }

    addTool(
        name = "course_save_check",
        description = "Save your check of one kp or one quiz. It goes to the tablet and shows the student the solutions, so call " +
            "it only when you are done judging. Needs one result for every problem of that kp or quiz, also the ones that " +
            "weren't attempted. Saving again replaces the earlier check, for example when the student argues and is right.",
        inputSchema = schema("section", "scope", "results") {
            string("section", "Note id or name")
            string("scope", "Kp id, or '$QUIZ_SCOPE' for a quiz note")
            putJsonObject("results") {
                put("type", "array")
                put("description", "One result per problem")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        string("problem_id", "Problem id")
                        boolean("solved", "True when the result is right and the reasoning holds")
                        boolean("slip", "True when the idea is right and only a small slip is wrong (default false)")
                        string("feedback", "Markdown: what is right, then the first wrong step and why")
                    }
                    putJsonArray("required") { listOf("problem_id", "solved", "feedback").forEach { add(it) } }
                }
            }
            string("summary", "One or two sentences about the whole kp or quiz, in Markdown")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val scopeId = args.reqString("scope")
            val results = args.reqObjects("results").mapIndexed { i, obj ->
                ProblemResult(
                    problemId = obj.optString("problem_id")
                        ?: throw IllegalArgumentException("results[$i]: missing 'problem_id'"),
                    solved = obj.optBool("solved")
                        ?: throw IllegalArgumentException("results[$i]: 'solved' must be true or false"),
                    slip = obj.optBool("slip") ?: false,
                    feedback = obj.optText("feedback", MAX_FEEDBACK)
                        ?: throw IllegalArgumentException("results[$i]: missing 'feedback'"),
                )
            }
            val summary = args.optText("summary", MAX_FEEDBACK).orEmpty()
            val sectionOpt = args.reqString("section")
            // The vault lock keeps two checks of the same kp in order.
            store.withVault(vaultId) {
                val note = findNote(sectionOpt)
                if (note.isQuiz) {
                    require(scopeId == QUIZ_SCOPE) { "Note '${note.section.name}' is a quiz, so scope must be '$QUIZ_SCOPE'" }
                } else {
                    note.chapter.kp(scopeId)
                }
                val expected = note.problems(scopeId).map { it.id }
                val given = results.map { it.problemId }
                val wrong = buildList {
                    (expected - given.toSet()).takeIf { it.isNotEmpty() }?.let { add("missing ${it.joinToString()}") }
                    (given - expected.toSet()).takeIf { it.isNotEmpty() }?.let { add("not in this scope: ${it.joinToString()}") }
                    given.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                        .takeIf { it.isNotEmpty() }?.let { add("given twice: ${it.joinToString()}") }
                }
                require(wrong.isEmpty()) {
                    "results must cover exactly the problems of '$scopeId': ${wrong.joinToString("; ")}. Nothing was saved."
                }
                val check = CourseCheck(
                    sectionId = note.section.id,
                    chapterSourceId = note.section.courseRef,
                    scopeId = scopeId,
                    results = results.sortedBy { expected.indexOf(it.problemId) },
                    summary = summary,
                    checkedAt = store.clock(),
                )
                val previous = previousCheck(note, scopeId)
                val unchanged = previous?.copy(checkedAt = check.checkedAt) == check
                if (!unchanged) {
                    val bytes = check.toJson().toByteArray()
                    val sha256 = sha256Hex(bytes)
                    mirrorAccess.putBlobBytes(
                        mirrorAccess.getMirrorMeta(vaultId).tenantId, sha256, COURSE_CONTENT_TYPE, bytes,
                    )
                    mirrorAccess.appendAttachSourceOp(
                        vaultId = vaultId,
                        notebookId = note.notebook.id,
                        sha256 = sha256,
                        filename = "Check: ${if (note.isQuiz) note.section.name else note.chapter.kp(scopeId).title}",
                        pageCount = 0,
                        kind = KIND_COURSE_CHECK,
                        externalSourceId = checkSourceId(note.section.id, scopeId),
                    )
                }
                jsonResult {
                    put("saved", true)
                    put("replaced", previous != null && !unchanged)
                    put("passed", check.passed)
                    put("solved", check.results.count { it.solved })
                    put("total", check.results.size)
                    put(
                        "next",
                        "Tell the student the result. The solutions are open on the tablet now. " +
                            (if (check.passed) "" else "Suggest more problems or the older skill to fix, but don't stop them from going on. ") +
                            "If they argue and are right, call course_save_check again.",
                    )
                }
            }
        }
    }
}

private fun findCourseSection(manifest: NotebookManifest, sectionOpt: String?): Pair<Notebook, SectionMeta> {
    val all = manifest.notebooks.sortedByDescending { it.id == manifest.activeNotebookId }
        .flatMap { nb -> nb.sections.map { nb to it } }
    fun isCourseNote(section: SectionMeta) =
        section.courseRef.isNotBlank() && (section.tag == NoteTag.CHAPTER || section.tag == NoteTag.QUIZ)

    fun courseNotes(): String = all.filter { isCourseNote(it.second) }
        .joinToString { (nb, s) -> "'${s.name}' in '${nb.name}' (${s.tag}, id ${s.id})" }.ifEmpty { "none yet" }

    val wanted = sectionOpt ?: manifest.activeSectionId
    val found = all.firstOrNull { it.second.id == wanted } ?: run {
        val named = all.filter { it.second.name.equals(wanted, ignoreCase = true) }
        val notes = named.filter { isCourseNote(it.second) }
        require(notes.size <= 1) {
            "Several course notes have that name, so pass the id: " +
                notes.joinToString { (nb, s) -> "${s.id} (${s.tag} in '${nb.name}')" }
        }
        notes.firstOrNull() ?: named.firstOrNull()
    } ?: throw IllegalArgumentException("Note not found: ${wanted.ifBlank { "(no active note)" }}. Course notes: ${courseNotes()}")
    require(isCourseNote(found.second)) {
        "Note '${found.second.name}' isn't a chapter or quiz note of a course. Course notes: ${courseNotes()}"
    }
    return found
}

private fun JsonObjectBuilder.noteFields(note: CourseNote) {
    putJsonObject("note") {
        put("section_id", note.section.id)
        put("name", note.section.name)
        put("tag", note.section.tag)
        put("notebook_name", note.notebook.name)
        put("chapter", note.section.courseRef)
        put("chapter_title", note.chapter.title)
    }
}

private fun JsonObjectBuilder.problemWork(
    problem: CourseProblem,
    isQuiz: Boolean,
    pages: List<WorkPage>,
    previous: CourseCheck?,
) {
    put("id", problem.id)
    if (isQuiz) put("kp_id", problem.kpId)
    put("kind", nameOf(ProblemKind.serializer(), problem.kind))
    put("question", problem.question)
    put("solution", problem.solution)
    putStrings("key_points", problem.keyPoints)
    put("attempted", pages.any { !it.isBlank })
    putJsonArray("scratches") {
        for ((scratch, scratchPages) in pages.groupBy { it.scratch }.toSortedMap()) {
            addObject {
                put("scratch", scratch)
                putJsonArray("pages") { scratchPages.forEach { add(JsonPrimitive(it.number)) } }
                if (scratchPages.all { it.isBlank }) put("blank", true)
            }
        }
    }
    previous?.results?.firstOrNull { it.problemId == problem.id }
        ?.let { put("previous_result", CourseJson.encodeToJsonElement(ProblemResult.serializer(), it)) }
}

private fun JsonObjectBuilder.pageFields(page: WorkPage) {
    put("problem", page.problemId)
    put("scratch", page.scratch)
    put("page", page.number)
}
