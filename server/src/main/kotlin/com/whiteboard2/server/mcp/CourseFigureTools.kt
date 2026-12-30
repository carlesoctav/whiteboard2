package com.whiteboard2.server.mcp

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseValidator
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.figureIdsIn
import com.whiteboard2.course.figureMark
import com.whiteboard2.server.course.CourseItem
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.course.figureUses
import com.whiteboard2.server.render.FigurePicture
import com.whiteboard2.server.render.FigureRenderer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.io.encoding.Base64

/** More than the validator allows, so that its own message is the one to see. */
private const val MAX_FIGURE_TEXT = 200_000
private const val MAX_VERIFY_IMAGES = 12
private const val EXCERPT = 1_200
private const val NOBODY_SAW_IT =
    "The server can't run it, so nobody has seen it. Open it in a browser if you have one ('wb2 course figure' writes the " +
        "page). Otherwise go through the code by hand for the smallest, the middle and the largest setting."

internal suspend fun drawFigure(figure: CourseFigure): FigurePicture = withContext(Dispatchers.IO) { FigureRenderer.draw(figure) }

/** The pictures of one answer. The `images` list in its JSON has one entry per picture, in the same order. */
internal class FigureImages {
    private val entries = ArrayList<Pair<String, String>>()
    val blocks = ArrayList<ContentBlock>()
    val count: Int get() = entries.size

    fun add(id: String, theme: String, png: ByteArray) {
        entries += id to theme
        blocks += TextContent("Figure $id, $theme:")
        blocks += ImageContent(data = Base64.encode(png), mimeType = "image/png")
    }

    fun addBoth(id: String, picture: FigurePicture) {
        picture.light?.let { add(id, "light", it) }
        picture.dark?.let { add(id, "dark", it) }
    }

    fun putEntries(json: JsonObjectBuilder, name: String = "images") {
        json.putJsonArray(name) {
            for ((id, theme) in entries) addObject { put("figure", id); put("theme", theme) }
        }
    }
}

internal fun jsonWithImages(images: FigureImages, build: JsonObjectBuilder.() -> Unit): CallToolResult =
    CallToolResult(content = listOf(TextContent(buildJsonObject(build).toString())) + images.blocks)

private fun JsonObjectBuilder.notDrawn(picture: FigurePicture) {
    if (picture.problems.isNotEmpty()) putStrings("not_drawn", picture.problems)
}

private fun CourseChapter.figure(id: String): CourseFigure = figures.firstOrNull { it.id == id }
    ?: throw IllegalArgumentException("Figure not found: $id (chapter has: ${figures.joinToString { it.id }.ifEmpty { "none" }})")

internal fun Server.registerCourseFigureTools(vaultId: String, store: CourseStore) {
    addTool(
        name = "course_put_figure",
        description = "Create or replace a figure of a chapter. Show it with ![[id]] on a line of its own in a step, a question " +
            "or a solution. Any change, also of the caption, clears its verification. Refused when the code breaks a rule. " +
            "Optional fields you leave out keep their value. 'not_drawn' in the result lists what the server can't draw.",
        inputSchema = schema("course", "chapter", "id", "caption", "code") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("id", "Figure id: lowercase words joined by '-', unique in the course")
            string("caption", "What to notice, in Markdown with \$...\$ math")
            string(
                "code",
                "drawn: one <svg> with a viewBox about 700 wide, no script and no <style>. interactive: HTML with a <script>. " +
                    "Colors only as var(--fg), --muted, --grid, --bg, --accent, --accent2, --accent3. Nothing from the internet",
            )
            enum("kind", "drawn = an SVG (default), interactive = HTML with its own script, such as a slider", FigureKind.serializer())
            integer("height", "Height in CSS pixels, 120 to 700 (default 320). The width is that of the page")
        },
        toolAnnotations = courseWrite,
    ) { req ->
        courseCall {
            val args = req.arguments
            val id = args.reqId("id")
            val caption = args.reqText("caption").trim()
            val code = args.reqText("code", MAX_FIGURE_TEXT).trim()
            var refused: List<String> = emptyList()
            var created = false
            val (chapter, figure) = store.withVault(vaultId) { courses ->
                val chapter = courses.chapter(args.reqString("course"), args.reqString("chapter"))
                val old = chapter.figures.firstOrNull { it.id == id }
                val figure = CourseFigure(
                    id = id,
                    kind = args.optEnum("kind", FigureKind.serializer()) ?: old?.kind ?: FigureKind.DRAWN,
                    caption = caption,
                    height = args.optInt("height") ?: old?.height ?: 320,
                    code = code,
                )
                created = old == null
                refused = CourseValidator.figureProblems(figure)
                val figures = if (old == null) chapter.figures + figure else chapter.figures.map { if (it.id == id) figure else it }
                val updated = chapter.copy(figures = figures)
                if (refused.isEmpty()) courses.saveChapter(updated)
                updated to figure
            }
            if (refused.isNotEmpty()) {
                return@courseCall jsonResult(isError = true) {
                    put("figure", id)
                    put("saved", false)
                    putStrings("problems", refused)
                    put("next", "Nothing was saved. Fix every problem and call course_put_figure again.")
                }
            }
            val picture = if (figure.kind == FigureKind.DRAWN) drawFigure(figure) else null
            val uses = chapter.figureUses(id).map { it.place }
            jsonResult {
                put("figure", id)
                put("created", created)
                put("kind", nameOf(FigureKind.serializer(), figure.kind))
                put("show_with", figureMark(id))
                putStrings("shown_in", uses)
                if (picture != null) notDrawn(picture)
                put(
                    "next",
                    (if (uses.isEmpty()) "Put ${figureMark(id)} on a line of its own in a step, a question or a solution. " else "") +
                        (if (picture?.problems.isNullOrEmpty()) "" else "Write the code without what 'not_drawn' lists, so that you can check the picture. ") +
                        "You will look at the figure when you verify it with course_next_unverified. course_get_figure shows it now.",
                )
            }
        }
    }

    addTool(
        name = "course_get_figure",
        description = "Read one figure of a draft: its code, and a drawn one also as two images, light and dark, as the tablet " +
            "shows it. An interactive one can't be run on the server.",
        inputSchema = schema("course", "chapter", "figure") {
            string("course", "Course id")
            string("chapter", "Chapter id")
            string("figure", "Figure id")
        },
        toolAnnotations = courseReadOnly,
    ) { req ->
        courseCall {
            val args = req.arguments
            val chapter = store.withVault(vaultId) { it.chapter(args.reqString("course"), args.reqString("chapter")) }
            val figure = chapter.figure(args.reqString("figure"))
            val images = FigureImages()
            val picture = if (figure.kind == FigureKind.DRAWN) drawFigure(figure).also { images.addBoth(figure.id, it) } else null
            jsonWithImages(images) {
                put("id", figure.id)
                put("kind", nameOf(FigureKind.serializer(), figure.kind))
                put("caption", figure.caption)
                put("height", figure.height)
                put("code", figure.code)
                putStrings("shown_in", chapter.figureUses(figure.id).map { it.place })
                if (picture != null) notDrawn(picture)
                images.putEntries(this)
                put(
                    "next",
                    if (picture == null) NOBODY_SAW_IT else "Change it with course_put_figure under the same id.",
                )
            }
        }
    }
}

/** The items that fit in one answer, with the pictures that they show. */
internal class ItemsWithFigures(val items: List<JsonObject>, val images: FigureImages)

/** Never shows a figure that only a solution shows together with its question. */
internal suspend fun CourseChapter.withFigures(items: List<CourseItem>): ItemsWithFigures {
    val images = FigureImages()
    val shown = ArrayList<JsonObject>()
    for (item in items) {
        val own = if (item.kind == CourseItem.FIGURE) figures.first { "figure:${it.id}" == item.id } else null
        val wanted = own?.let(::listOf) ?: figureIdsIn(item.question).distinct().mapNotNull { id -> figures.firstOrNull { it.id == id } }
        val drawn = wanted.count { it.kind == FigureKind.DRAWN } * (if (own != null) 2 else 1)
        if (shown.isNotEmpty() && images.count + drawn > MAX_VERIFY_IMAGES) break
        val pictures = wanted.associateWith { if (it.kind == FigureKind.DRAWN) drawFigure(it) else null }
        shown += buildJsonObject {
            put("id", item.id)
            put("kind", item.kind)
            if (own != null) {
                figureItem(this@withFigures, own, pictures[own])
            } else {
                put("question", item.question)
                if (pictures.isNotEmpty()) {
                    putJsonArray("figures") {
                        for ((figure, picture) in pictures) {
                            addObject {
                                put("id", figure.id)
                                put("caption", figure.caption)
                                if (picture == null) put("note", "Interactive, so there is no image. Read it with course_get_figure.")
                                else notDrawn(picture)
                            }
                        }
                    }
                }
            }
        }
        for ((figure, picture) in pictures) {
            if (own != null) picture?.let { images.addBoth(figure.id, it) }
            else picture?.light?.let { images.add(figure.id, "light", it) }
        }
    }
    return ItemsWithFigures(shown, images)
}

private fun JsonObjectBuilder.figureItem(chapter: CourseChapter, figure: CourseFigure, picture: FigurePicture?) {
    put("figure_kind", nameOf(FigureKind.serializer(), figure.kind))
    put("caption", figure.caption)
    putJsonArray("shown_in") {
        for (use in chapter.figureUses(figure.id)) {
            addObject {
                put("place", use.place)
                // The solution itself stays hidden until its own item is answered.
                if (!use.isSolution) put("text", excerpt(use.text, figureMark(figure.id)))
            }
        }
    }
    if (picture == null) put("note", NOBODY_SAW_IT) else notDrawn(picture)
    if (picture?.light == null) put("code", figure.code)
}

/** The part of [text] around [mark], cut at line ends where possible. */
private fun excerpt(text: String, mark: String): String {
    val at = text.indexOf(mark)
    if (at < 0) return text.take(2 * EXCERPT)
    var from = (at - EXCERPT).coerceAtLeast(0)
    var to = (at + mark.length + EXCERPT).coerceAtMost(text.length)
    if (from > 0) from = text.indexOf('\n', from).takeIf { it in 0..at }?.plus(1) ?: from
    if (to < text.length) to = text.lastIndexOf('\n', to).takeIf { it > at } ?: to
    return (if (from > 0) "[...]\n" else "") + text.substring(from, to) + (if (to < text.length) "\n[...]" else "")
}
