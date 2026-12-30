package com.whiteboard2.server.mcp

import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.WbDocument
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Page numbers from 1 of the pages with ink or a picture. */
internal fun writtenPages(doc: WbDocument): List<Int> =
    doc.pages.withIndex().filter { (_, page) -> page.strokes.isNotEmpty() || page.images.isNotEmpty() }.map { it.index + 1 }

private fun FoundNote.problems() = note.items.filter { it.type == ItemType.PROBLEM }.map { FoundItem(notebook, note, it) }

internal fun Server.registerReviewTools(context: ToolContext) {
    registerContextAndRender(context, NoteType.QUIZ)
    registerContextAndRender(context, NoteType.REVIEW)
}

private fun Server.registerContextAndRender(context: ToolContext, type: NoteType) = with(context) {
    val kind = type.dbValue
    val which = "Id or name (default: the newest $kind with work to mark, else the newest)"

    // Asked late, because the desktop adds the tools that change problems after these.
    fun canChange() = "wb_problem_mark" in tools

    /** Null when there is none and none was asked for. */
    fun find(view: ToolContext.View, query: String?): FoundNote? {
        if (query != null) return view.lookup.note(query, type)
        return view.lookup.notes(type = type).maxWithOrNull(
            compareBy<FoundNote> { found -> found.problems().any { it.item.needsMark } }.thenBy { it.note.updatedAt },
        )
    }

    addTool(
        name = "wb_${kind}_context",
        description = "Everything you need to work on a $kind, in one call: its problems with statement, solution, status and earlier marks, " +
            "the PDFs, and what to do next. Call this when the user says \"check my $kind\" or \"make a $kind\".",
        inputSchema = params { text(kind, which) },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val found = find(view, req.arguments.optString(kind))
                ?: return@toolCall CallToolResult(
                    content = listOf(
                        TextContent("There is no $kind yet.\n\n" + howToMake(kind, canChange())),
                        jsonText {
                            with(view) { putMirror() }
                            putJsonArray("notebooks") {
                                for (nb in view.lookup.manifest.notebooks) addJsonObject {
                                    put("id", nb.id)
                                    put("name", nb.name)
                                    putJsonArray("sources") { nb.sources.forEach { add(view.sourceJson(nb, it)) } }
                                }
                            }
                        },
                    ),
                )
            val texts = renderer.readItems(vaultId, found.note.id).associateBy { it.id }
            val problems = found.problems()
            CallToolResult(
                content = listOf(
                    TextContent(whatToDo(kind, found, problems, canChange())),
                    jsonText {
                        with(view) { putMirror() }
                        putJsonObject(kind) {
                            put("id", found.note.id)
                            put("name", found.note.name)
                            put("notebook_id", found.notebook.id)
                            put("notebook_name", found.notebook.name)
                            put("updated_at", found.note.updatedAt)
                            val own = writtenPages(renderer.readDocument(vaultId, found.note.id))
                            put("written_pages", buildJsonArray { own.forEach { add(JsonPrimitive(it)) } })
                        }
                        putJsonArray("problems") {
                            for (problem in problems) addJsonObject {
                                putItem(problem)
                                val pages = writtenPages(renderer.readDocument(vaultId, problem.item.id))
                                put("written_pages", buildJsonArray { pages.forEach { add(JsonPrimitive(it)) } })
                                texts[problem.item.id]?.let { putTexts(it) }
                            }
                        }
                        putJsonArray("sources") { found.notebook.sources.forEach { add(view.sourceJson(found.notebook, it)) } }
                        val others = view.lookup.notes(type = type).filter { it.note.id != found.note.id }
                        if (others.isNotEmpty()) putJsonArray("others") {
                            for (other in others) addJsonObject {
                                put("id", other.note.id)
                                put("name", other.note.name)
                                put("notebook_name", other.notebook.name)
                                put("problems_to_mark", other.problems().count { it.item.needsMark })
                            }
                        }
                    },
                ),
            )
        }
    }

    addTool(
        name = "wb_${kind}_render",
        description = "Look at the student's handwriting on all problems of a $kind, or on one. Returns only pages with writing, " +
            "at most $MAX_WORK_PAGES in one call.",
        inputSchema = params {
            text(kind, which)
            text("problem", "Id or title of one problem (default: all)")
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val one = req.arguments.optString("problem")
            val found = checkNotNull(find(view, req.arguments.optString(kind))) { "There is no $kind yet. Call wb_${kind}_context to see how to make one." }
            val problems = if (one != null) listOf(view.lookup.item(ItemType.PROBLEM, one, found.notebook.id, found.note.id)) else found.problems()
            val written = problems.filter { it.item.writtenPages > 0 }
            check(written.isNotEmpty()) {
                "The student hasn't written anything on ${if (one != null) "'${problems.single().item.title}'" else "the problems of '${found.note.name}'"} yet."
            }
            // What must be marked comes first, in case not all of it fits.
            renderWork(view, written.sortedByDescending { it.item.needsMark })
        }
    }
}

private const val READ_ONLY_CONNECTION = "This connection can only read. To save marks or problems, use the 2Sigma server's own connection."

private fun howToMake(kind: String, canChange: Boolean): String {
    if (!canChange) return READ_ONLY_CONNECTION
    val about = if (kind == NoteType.REVIEW.dbValue) "what the student has learned before" else "what the student is reading now"
    return """
        How to make a $kind:
        1. Ask what it should cover, unless you know. wb_context shows what the student is working on.
        2. Read those pages of the book with wb_read_source_pages. A $kind is about $about.
        3. Call wb_problem_add(notebook, ...) once for each problem. Take problems from the book when you can, and set reference and source_page. wb_problem_list shows the problems that are there already, which a $kind can have too.
        4. Call wb_create_note(notebook, name, type="$kind", items="...") with the ids of the problems, in order.
        5. Tell the student that the $kind is on the tablet. Don't show the solutions.
    """.trimIndent()
}

private fun whatToDo(kind: String, found: FoundNote, problems: List<FoundItem>, canChange: Boolean): String {
    val toMark = problems.filter { it.item.needsMark }
    val state = when {
        problems.isEmpty() -> "The $kind '${found.note.name}' has no problems yet."
        toMark.isEmpty() -> "Nothing in the $kind '${found.note.name}' needs a mark now."
        else -> "To mark in the $kind '${found.note.name}': ${toMark.joinToString { "'${it.item.title}'" }}."
    }
    if (!canChange) return "$state\n\n$READ_ONLY_CONNECTION\n\nThe solutions below are for you. Don't show one while solution_unlocked is false."
    return state + "\n\n" + """
        How to mark:
        1. Call wb_${kind}_render(${kind}="${found.note.id}") and read every line of the handwriting before you judge.
        2. Judge each problem with needs_mark=true against its statement and solution. Another correct method is correct too.
        3. Call wb_problem_mark once for each: verdict correct, partial or wrong, and one to three short sentences in Typst that point at the student's own line, such as "Line 3: this needs ${'$'}epsilon > 0${'$'}." Say where it goes wrong, not how to finish.
        4. A problem with status "new" has no writing. Don't mark it.
        5. If you can't read something, say so and ask. Don't guess.

        Solutions: the ones below are for you. While solution_unlocked is false, don't show or quote them, also not in a mark or in the chat. Call wb_problem_unlock only when you have seen a real attempt and the student is done with the problem or wants the solution.

        To add a problem: read the page of the book with wb_read_source_pages, call wb_problem_add(notebook="${found.notebook.id}", ...) with reference and source_page, then wb_item_place(item, note="${found.note.id}").
    """.trimIndent()
}
