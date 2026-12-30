package com.whiteboard2.server.mcp

import com.whiteboard2.db.WbReader
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.model.Verdict
import com.whiteboard2.server.render.RenderTarget
import com.whiteboard2.server.render.parsePageSpec
import com.whiteboard2.server.typst.CheckedTypst
import com.whiteboard2.server.typst.TypstException
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.CryptoUtil
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** In one answer. More pictures make a chat AI drop some, or refuse the answer. */
internal const val MAX_WORK_PAGES = 6
private const val WORK_SCALE = 1.25

internal const val EXAMPLE_BODY =
    "Let \$f: [a, b] -> RR\$ be continuous. Show that for every \$epsilon > 0\$ there is a \$delta > 0\$ with\n" +
        "\$ |f(x) - f(y)| < epsilon quad \"whenever\" quad |x - y| < delta. \$"

private const val DRAWING_RULE = "Drawings and layout (line, rect, circle, curve, grid, align, place) only work inside #html.frame. " +
    "They follow the student's dark or light mode by themselves, so leave the color out, or use rgb(fg), rgb(muted), rgb(accent). Never black or white. "

private const val PICTURE_RULE = "Look at the returned picture before you go on: it shows the text in dark mode. "

private const val PROBLEM_TYPST_RULE = "Typst compiled to HTML (--features html), not LaTeX or Markdown: \$x^2\$ inline, " +
    "\$ integral_0^1 f(x) dif x \$ display (native MathML), RR, epsilon, (a)/(b), *bold*, _italic_, #html.frame(...) for vector diagrams. " +
    DRAWING_RULE + "Static only (scripts are stripped on problems so tapping opens scratch pages). Strictly offline: no @preview packages or external URLs."

private const val EXPLANATION_TYPST_RULE = "Typst compiled to HTML (--features html), not LaTeX or Markdown: full freedom for static math " +
    "(\$x^2\$ -> MathML, #html.frame(...) -> inline SVG) OR interactive HTML/CSS/JS widgets, games, calculators, graphs and simulations via " +
    "#html.elem(\"button\", attrs: (id: \"b\"))[Click], #html.elem(\"canvas\", attrs: (id: \"c\", width: \"400\", height: \"240\"))[], " +
    "#html.elem(\"style\", \"...\") and #html.elem(\"script\", ```js ... ```.text) (pass CSS/JS as a string or raw .text, never [...] blocks). " +
    "Pre-injected CSS vars: var(--bg), var(--fg), var(--surface), var(--muted), var(--accent), var(--border) (Typst vars: dark, fg, bg, surface, muted, accent, border). " +
    DRAWING_RULE + "A script that doesn't end is stopped, and the student then sees that the explanation is broken. " +
    "The student swipes to leave, except from a button, input, canvas, or an element with touch or pointer handlers of its own. " +
    "Runs offline in an allow-scripts iframe: no external URLs, CDNs, or @preview packages."

private fun Params.itemTexts(isProblem: Boolean, isNew: Boolean) {
    text("title", "Short plain text for lists, no math", required = isNew)
    text(
        "body",
        if (isProblem) {
            "The statement, complete, without hints or the answer. " + PROBLEM_TYPST_RULE
        } else {
            "Static Typst explanation or interactive HTML/CSS/JS widget. " + EXPLANATION_TYPST_RULE
        },
        required = isNew,
    )
    if (isProblem) text("solution", "The full solution in Typst (HTML/MathML, static). The student can't see it until you call wb_problem_unlock", required = isNew)
    text("reference", "Where it comes from, such as 'Abbott, Exercise 1.3.4'" + if (isNew) "" else ". Empty text removes it")
    text("source", "The PDF it comes from: file name or SHA-256 " + if (isNew) "(default: the open PDF of the notebook)" else "(default: as it was)")
    int("source_page", "Page of that PDF, from 1. The student swipes from here to that page")
    int("position", "Place in the note from 1" + if (isNew) " (default: at the end)" else "")
}

private fun JsonObject?.has(key: String): Boolean = this?.get(key)?.jsonPrimitive?.contentOrNull != null

private fun plainTitle(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").also {
    require(it.length <= 200) { "The title is longer than 200 characters" }
}

/** The PDF and its page that an item points to, checked against the PDFs of the notebook. */
private fun ToolContext.sourceOf(view: ToolContext.View, notebook: Notebook, args: JsonObject?, sha256: String, page: Int): Pair<String, Int> {
    val source = args.optString("source")?.let { view.lookup.source(notebook.id, it).second }
    val newSha = source?.sha256 ?: sha256
    val newPage = args.optInt("source_page") ?: if (source != null && source.sha256 != sha256) 0 else page
    if (args.has("source_page")) {
        val pdf = notebook.sources.firstOrNull { it.sha256 == newSha } ?: notebook.activeSource
        requireNotNull(pdf) { "The notebook '${notebook.name}' has no PDF, so source_page points to nothing. Add the PDF first." }
        val pages = pdf.pageCount
        require(newPage >= 1 && (pages == 0 || newPage <= pages)) {
            if (pages > 0) "source_page must be between 1 and $pages for '${pdf.name}'" else "source_page must be at least 1 for '${pdf.name}'"
        }
        // Without a name it is the PDF that is open now. Another may be open when the student gets here.
        return pdf.sha256 to newPage
    }
    return newSha to newPage
}

/** The ops that put [item] at [position], from 1. The items after it move down. */
private fun place(read: WbReader, item: Item, position: Int?): List<WbOpPayload> {
    require(position == null || position >= 1) { "position counts from 1" }
    val others = read.itemsOf(item.noteId).filter { it.id != item.id }
    if (position == null) {
        val isNew = item.position < 0
        return listOf(WbOpPayload.UpsertItem(if (isNew) item.copy(position = (others.maxOfOrNull { it.position } ?: -1) + 1) else item))
    }
    val now = item.updatedAt
    val order = others.toMutableList().apply { add((position - 1).coerceAtMost(size), item) }
    return order.withIndex().filter { (i, it) -> it.id == item.id || it.position != i }
        .map { (i, it) ->
            val updatedAt = if (it.id == item.id) now else maxOf(now, it.updatedAt + 1)
            WbOpPayload.UpsertItem(it.copy(position = i, updatedAt = updatedAt, marks = emptyList()))
        }
}

private fun JsonObjectBuilder.putCheck(checks: Map<String, CheckedTypst>) {
    val checked = checks.values.all { it.checked }
    put("typst_checked", checked)
    if (!checked) put("typst_note", "This server has no Typst, so the text was not checked. Read it again yourself.")
    val warnings = checks.flatMap { (name, check) -> check.warnings.map { "$name: $it" } }
    if (warnings.isNotEmpty()) putJsonArray("typst_warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
    val pictures = checks.filterValues { it.preview != null }.keys
    if (pictures.isNotEmpty()) putJsonArray("previews") { pictures.forEach { add(JsonPrimitive(it)) } }
}

private fun previews(checks: Map<String, CheckedTypst>) = checks.values.map { it.preview }.toTypedArray()

internal fun Server.registerItemTools(context: ToolContext) = with(context) {
    addTool(
        name = "wb_problem_list",
        description = "List problems with their status: new (nothing written), started (written, not marked), " +
            "try_again (last mark was partial or wrong), solved. 'needs_mark' is true when the student wrote after the last mark.",
        inputSchema = params {
            text("notebook", "Id or name (default: all notebooks)")
            text("note", "Id or name of a note, quiz or review (default: all)")
            text("status", "Only problems with this status", values = ProblemStatus.entries.map { it.name.lowercase() })
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val args = req.arguments
            val status = args.optString("status")?.let { raw ->
                requireNotNull(ProblemStatus.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }) {
                    "There is no status '$raw'. Use one of: ${ProblemStatus.entries.joinToString { it.name.lowercase() }}"
                }
            }
            val view = view()
            val note = args.optString("note")
            val notes = if (note != null) listOf(view.lookup.note(args.optString("notebook"), note)) else view.lookup.notes(args.optString("notebook"))
            result {
                with(view) { putMirror() }
                putJsonArray("problems") {
                    for (n in notes) {
                        n.note.items.filter { it.type == ItemType.PROBLEM && (status == null || it.status == status) }
                            .forEach { add(itemJson(FoundItem(n.notebook, n.note, it))) }
                    }
                }
            }
        }
    }

    registerGet(context, ItemType.PROBLEM)
    registerGet(context, ItemType.EXPLANATION)

    addTool(
        name = "wb_problem_render",
        description = "Look at the student's handwriting on a problem. By default all pages with writing, at most $MAX_WORK_PAGES in one call. " +
            "Always do this before you mark a problem or unlock its solution.",
        inputSchema = params {
            text("problem", "Id or title", required = true)
            text("page", "Pages of the problem from 1: '2', '1-3' or 'all' (default: every page with writing)")
            text("theme", "'light' or 'dark' (default light)", values = listOf("light", "dark"))
            number("scale", "0.5 to 3.0 (default $WORK_SCALE). Use 2 for small writing")
        },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val found = view.lookup.item(ItemType.PROBLEM, args.reqString("problem"))
            check(found.item.writtenPages > 0 || args.optString("page") != null) { "The student hasn't written anything on '${found.item.title}' yet." }
            renderWork(view, listOf(found), args.optString("page"), args.optString("theme"), args.optDouble("scale"))
        }
    }
}

/** The pages of [problems] with writing, or [pageSpec] of the only one. Each picture comes after a line that names it. */
internal suspend fun ToolContext.renderWork(
    view: ToolContext.View,
    problems: List<FoundItem>,
    pageSpec: String? = null,
    theme: String? = null,
    scale: Double? = null,
): CallToolResult {
    val wanted = problems.flatMap { found ->
        val doc = renderer.readDocument(vaultId, found.item.id)
        val pages = if (pageSpec != null) parsePageSpec(pageSpec, doc.pages.size) else writtenPages(doc)
        pages.map { found to it }
    }
    val rendered = wanted.take(MAX_WORK_PAGES).map { (found, page) ->
        found to renderer.renderPages(
            vaultId, RenderTarget(found.notebook, found.note, found.item), "$page", theme ?: "light", scale ?: WORK_SCALE,
        ).single()
    }
    val left = wanted.drop(MAX_WORK_PAGES).groupBy({ it.first }, { it.second })
    return CallToolResult(
        content = listOf(
            jsonText {
                with(view) { putMirror() }
                putJsonArray("pages") { rendered.forEach { (_, page) -> add(renderedJson(page)) } }
                if (left.isNotEmpty()) {
                    putJsonArray("not_shown") {
                        left.forEach { (found, pages) ->
                            addJsonObject {
                                put("problem_id", found.item.id)
                                put("problem_title", found.item.title)
                                put("pages", pages.joinToString(","))
                            }
                        }
                    }
                    put("next", "Call wb_problem_render with 'problem' and 'page' for the pages in not_shown.")
                }
            },
        ) + rendered.flatMap { (found, page) ->
            listOf(
                TextContent("Problem '${found.item.title}' (${found.item.id}), page ${page.pageNumber} of ${page.totalPages}:"),
                image(page.file.readBytes(), page.mimeType),
            )
        },
    )
}

private fun Server.registerGet(context: ToolContext, type: ItemType) = with(context) {
    val kind = type.dbValue
    val isProblem = type == ItemType.PROBLEM
    addTool(
        name = "wb_${kind}_get",
        description = if (isProblem) {
            "One problem in full: statement, solution, status, earlier marks, and pictures of the texts. " +
                "The solution is for you. While solution_unlocked is false, don't show it or quote it to the student."
        } else {
            "One explanation in full: its Typst text and a picture of it, in which buttons, canvases and scripts do nothing."
        },
        inputSchema = params { text(kind, "Id or title", required = true) },
        toolAnnotations = READ_ONLY,
    ) { req ->
        toolCall {
            val view = view()
            val found = view.lookup.item(type, req.arguments.reqString(kind))
            val item = renderer.readItems(vaultId, found.note.id).first { it.id == found.item.id }
            // It is saved already, so an error is only something to report.
            val problems = ArrayList<String>()
            val checks = buildMap {
                for ((name, text) in listOf("body" to item.body, "solution" to item.solution)) {
                    if (text.isBlank()) continue
                    try {
                        put(name, typst.check(name, text))
                    } catch (e: TypstException) {
                        problems += e.message.orEmpty()
                    }
                }
            }
            result(*previews(checks)) {
                with(view) { putMirror() }
                putItem(found)
                putTexts(item)
                putCheck(checks)
                if (problems.isNotEmpty()) putJsonArray("typst_errors") { problems.forEach { add(JsonPrimitive(it)) } }
            }
        }
    }
}

internal fun JsonObjectBuilder.putTexts(item: Item) {
    put("body", item.body)
    if (item.type != ItemType.PROBLEM) return
    put("solution", item.solution)
    putJsonArray("marks") {
        for (mark in item.marks) addJsonObject {
            put("verdict", mark.verdict.dbValue)
            put("feedback", mark.feedback)
            put("created_at", mark.createdAt)
        }
    }
}

internal fun Server.registerItemChanges(context: ToolContext, send: SendChange) {
    for (type in ItemType.entries) {
        registerAdd(context, send, type)
        registerEdit(context, send, type)
        registerDelete(context, send, type)
    }
    registerMark(context, send)
    registerUnlock(context, send)
}

private fun Server.registerAdd(context: ToolContext, send: SendChange, type: ItemType) = with(context) {
    val kind = type.dbValue
    val isProblem = type == ItemType.PROBLEM
    addTool(
        name = "wb_${kind}_add",
        description = if (isProblem) {
            "Add one problem to a note, usually a quiz or review. Take it from the textbook when you can: read the page with " +
                "wb_read_source_pages, keep the book's wording, and set reference and source_page. Texts are Typst compiled to HTML " +
                "(--features html) locally on the tablet and validated first: on an error nothing is saved and you get the line. " +
                "Use clean Typst math (MathML) and #html.frame(...) for vector diagrams; scripts are stripped on problems so tapping opens scratch pages. " +
                PICTURE_RULE + "Example body:\n" + EXAMPLE_BODY
        } else {
            "Attach an explanation to a note — full freedom: static Typst math/diagrams OR rich interactive HTML/CSS/JS widgets, games, " +
                "calculators, graphs and simulations rendered locally via Typst HTML (--features html) in an offline allow-scripts iframe. " +
                "Use #html.elem(\"style\", \"...\"), #html.elem(\"script\", ```js ... ```.text) (string or raw .text, never [...] blocks), " +
                "#html.elem(\"button\"/\"canvas\", ...), #html.frame(...) for SVG, and \$...\$ for MathML, with pre-injected theme vars " +
                "(--bg, --fg, --surface, --muted, --accent, --border). Validated first: on error nothing is saved and you get the line. " +
                PICTURE_RULE + "In it buttons, inputs and canvases are only boxes with their names, and scripts don't run. " +
                "Point to the book with reference and source_page when helpful."
        },
        inputSchema = params {
            text("note", "Id or name of the note", required = true)
            itemTexts(isProblem, isNew = true)
        },
        toolAnnotations = ADDS,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val found = view.lookup.note(null, args.reqString("note"))
            val title = plainTitle(args.reqString("title"))
            val body = args.reqString("body")
            val solution = if (isProblem) args.reqString("solution") else ""
            val (sha256, page) = sourceOf(view, found.notebook, args, "", 0)
            val checks = buildMap {
                put("body", typst.check("body", body))
                if (isProblem) put("solution", typst.check("solution", solution))
            }
            val now = System.currentTimeMillis()
            val item = Item(
                id = "$kind-${CryptoUtil.randomHex(8)}", noteId = found.note.id, type = type, title = title, body = body, solution = solution,
                reference = args.optString("reference")?.trim().orEmpty(), sourceSha256 = sha256, sourcePage = page,
                position = -1, createdAt = now, updatedAt = now,
            )
            send(found.notebook.id) { place(it, item, args.optInt("position")) }
            val saved = view().lookup.item(type, item.id)
            result(*previews(checks)) {
                putItem(saved)
                putCheck(checks)
            }
        }
    }
}

private fun Server.registerEdit(context: ToolContext, send: SendChange, type: ItemType) = with(context) {
    val kind = type.dbValue
    val isProblem = type == ItemType.PROBLEM
    addTool(
        name = "wb_${kind}_edit",
        description = if (isProblem) {
            "Change a problem. Give only what changes, each text in full. " +
                "Once the student has written on it, only fix mistakes, and add a new problem for anything else. " +
                "Texts are validated by Typst HTML compilation (--features html) first, as in wb_problem_add (static math + #html.frame(...); scripts are stripped). " + PICTURE_RULE.trim()
        } else {
            "Change an explanation (static Typst or interactive HTML/CSS/JS widget). Give only what changes, each text in full. " +
                "Text is validated by Typst HTML compilation (--features html) first, as in wb_explanation_add. " + PICTURE_RULE.trim()
        },
        inputSchema = params {
            text(kind, "Id or title", required = true)
            itemTexts(isProblem, isNew = false)
        },
        toolAnnotations = CHANGES,
    ) { req ->
        toolCall {
            val args = req.arguments
            val view = view()
            val found = view.lookup.item(type, args.reqString(kind))
            val body = args.optString("body")
            val solution = if (isProblem) args.optString("solution") else null
            val (sha256, page) = sourceOf(view, found.notebook, args, found.item.sourceSha256, found.item.sourcePage)
            val checks = buildMap {
                body?.let { put("body", typst.check("body", it)) }
                solution?.let { put("solution", typst.check("solution", it)) }
            }
            send(found.notebook.id) { read ->
                val old = checkNotNull(read.item(found.item.id)) { "'${found.item.title}' was deleted" }
                val new = old.copy(
                    title = args.optString("title")?.let(::plainTitle) ?: old.title,
                    body = body ?: old.body,
                    solution = solution ?: old.solution,
                    reference = if (args.has("reference")) args.optString("reference")?.trim().orEmpty() else old.reference,
                    sourceSha256 = sha256,
                    sourcePage = page,
                    updatedAt = maxOf(System.currentTimeMillis(), old.updatedAt + 1),
                    marks = emptyList(),
                )
                place(read, new, args.optInt("position"))
            }
            val saved = view().lookup.item(type, found.item.id)
            result(*previews(checks)) {
                putItem(saved)
                if (checks.isNotEmpty()) putCheck(checks)
            }
        }
    }
}

private fun Server.registerDelete(context: ToolContext, send: SendChange, type: ItemType) = with(context) {
    val kind = type.dbValue
    addTool(
        name = "wb_${kind}_delete",
        description = if (type == ItemType.PROBLEM) {
            "Delete a problem that you added. Refused once the student has written on it, because that would hide the handwriting."
        } else {
            "Delete an explanation that you added."
        },
        inputSchema = params { text(kind, "Id or title", required = true) },
        toolAnnotations = DELETES,
    ) { req ->
        toolCall {
            val found = view().lookup.item(type, req.arguments.reqString(kind))
            send(found.notebook.id) { read ->
                check(problemNow(read, found)?.writtenPages.let { it == null || it == 0 }) {
                    "The student has written on '${found.item.title}', so it can't be deleted."
                }
                val deletedAt = maxOf(System.currentTimeMillis(), read.item(found.item.id)?.updatedAt ?: 0L)
                listOf(WbOpPayload.DeleteItem(found.item.id, deletedAt))
            }
            result {
                put("deleted", true)
                put("id", found.item.id)
                put("title", found.item.title)
            }
        }
    }
}

/** The problem as it is at this moment, inside the change. */
private fun problemNow(read: WbReader, found: FoundItem): ItemMeta? =
    read.manifest().notebooks.flatMap { it.problems }.firstOrNull { it.id == found.item.id }

private fun requireInk(read: WbReader, found: FoundItem, why: String): ItemMeta {
    val now = checkNotNull(problemNow(read, found)) { "'${found.item.title}' was deleted" }
    check(now.writtenPages > 0) { "The student hasn't written anything on '${found.item.title}' yet, $why" }
    return now
}

private fun Server.registerMark(context: ToolContext, send: SendChange) = with(context) {
    addTool(
        name = "wb_problem_mark",
        description = "Save your judgement of the student's handwriting on a problem. Look at it with wb_problem_render first. " +
            "Refused when nothing is written. Feedback is one to three short sentences in Typst (compiled to HTML/MathML, validated first) " +
            "that point at the student's own line, such as \"Line 3: this needs \$epsilon > 0\$.\" Say where it goes wrong, not how to finish. " +
            "A mark must never reveal a locked solution. A correct method that differs from the solution is correct. Marks are kept; a new one doesn't replace the old.",
        inputSchema = params {
            text("problem", "Id or title", required = true)
            text("verdict", "correct, partial (right idea, but a gap or mistake) or wrong", required = true, values = Verdict.entries.map { it.dbValue })
            text("feedback", "Typst (HTML/MathML), one to three short sentences", required = true)
        },
        toolAnnotations = ADDS,
    ) { req ->
        toolCall {
            val args = req.arguments
            val found = view().lookup.item(ItemType.PROBLEM, args.reqString("problem"))
            val raw = args.reqString("verdict")
            val verdict = requireNotNull(Verdict.entries.firstOrNull { it.dbValue == raw.lowercase() }) {
                "There is no verdict '$raw'. Use one of: ${Verdict.entries.joinToString { it.dbValue }}"
            }
            val feedback = args.reqString("feedback")
            val check = typst.check("feedback", feedback)
            send(found.notebook.id) { read ->
                val now = requireInk(read, found, "so there is nothing to mark.")
                // Never before the writing it is about, also when the clock of the tablet is ahead.
                val at = maxOf(System.currentTimeMillis(), now.workedAt, now.markedAt + 1)
                listOf(WbOpPayload.AddMark(Mark("mark-${CryptoUtil.randomHex(8)}", found.item.id, verdict, feedback, at)))
            }
            val saved = view().lookup.item(ItemType.PROBLEM, found.item.id)
            result {
                putItem(saved)
                put("verdict", verdict.dbValue)
                putCheck(mapOf("feedback" to CheckedTypst(check.checked, warnings = check.warnings)))
            }
        }
    }
}

private fun Server.registerUnlock(context: ToolContext, send: SendChange) = with(context) {
    addTool(
        name = "wb_problem_unlock",
        description = "Let the student read the solution of a problem in the app. This can't be undone. First look at the attempt with " +
            "wb_problem_render and judge that it was a real one: a line that starts the problem and goes on, not a scribble or a copy of the statement. " +
            "If it wasn't, don't unlock, and say what to try. Refused when nothing is written.",
        inputSchema = params { text("problem", "Id or title", required = true) },
        toolAnnotations = CHANGES,
    ) { req ->
        toolCall {
            val found = view().lookup.item(ItemType.PROBLEM, req.arguments.reqString("problem"))
            send(found.notebook.id) { read ->
                val now = requireInk(read, found, "so the solution stays locked. The student must try first.")
                if (now.solutionUnlocked) emptyList() else listOf(WbOpPayload.UnlockSolution(found.item.id, System.currentTimeMillis()))
            }
            val saved = view().lookup.item(ItemType.PROBLEM, found.item.id)
            result { putItem(saved) }
        }
    }
}
