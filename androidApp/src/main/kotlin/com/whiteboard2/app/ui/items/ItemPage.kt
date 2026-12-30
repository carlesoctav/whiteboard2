package com.whiteboard2.app.ui.items

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.model.Verdict
import com.whiteboard2.typst.TypstPage
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.min
import kotlin.math.roundToInt

/** What assets/typst holds, see its README. Compiled HTML from another version isn't reused. */
internal const val COMPILER_VERSION = "typst-wasm 1.0.0 (typst 0.15.0), html"

/** Typst's 12pt then look like 18sp. */
private const val DP_PER_PT = 1.5f
private const val WIDEST_COLUMN_DP = 840f

private const val PAGE_MARGIN_PT = 18

/** The column that the texts are in: [widthDp] on the screen, and [widthPt] for Typst. */
internal data class Column(val widthDp: Float, val widthPt: Int) {
    val scale: Float get() = widthDp / widthPt
}

internal fun columnFor(screenWidthDp: Float, fontScale: Float): Column {
    val width = min(screenWidthDp, WIDEST_COLUMN_DP).coerceAtLeast(1f)
    val safeFontScale = fontScale.coerceAtLeast(0.1f)
    return Column(width, (width / (DP_PER_PT * safeFontScale)).roundToInt().coerceAtLeast(1))
}

/** What page.js draws. The shown item comes first, then its neighbours, which it prepares. */
@Serializable
internal data class WebPage(
    /** Goes into the links, so a tap on an outdated page is ignored. */
    val render: Int,
    val dark: Boolean,
    /** CSS pixels per Typst point. */
    val scale: Float,
    /** In CSS pixels, as is [margin]. */
    val column: Float,
    val margin: Float,
    /** To turn a compiler's line into one of the text. */
    val linesBefore: Int,
    /** By CSS variable name without the dashes. */
    val colors: Map<String, String>,
    val items: List<WebItem>,
)

@Serializable
internal data class WebItem(
    val id: String,
    val source: String,
    val title: String,
    val status: WebStatus?,
    val opensPages: Boolean,
    val interactive: Boolean = false,
    val statement: WebText,
    val marks: List<WebMark>,
    val solution: WebText?,
    /** Its script never ended, so it isn't run again. */
    val stuck: Boolean = false,
    /** What the AI wrote. Only the app uses it. */
    @Transient val body: String = "",
)

/** A whole Typst document. [key] names its picture in the cache. */
@Serializable
internal data class WebText(val key: String, val typst: String)

/** [tone] picks the icon and the color. */
@Serializable
internal data class WebStatus(val tone: String, val label: String)

@Serializable
internal data class WebMark(val id: String, val tone: String, val label: String, val date: String, val feedback: WebText?)

/** The shown item, then the one after it and the one before it. */
internal fun itemsToDraw(items: List<Item>, index: Int): List<Item> =
    listOf(index, index + 1, index - 1).mapNotNull(items::getOrNull)

internal fun webItem(
    item: Item,
    column: Column,
    dark: Boolean,
    /** Bodies of explanations whose script never ended. */
    stuckBodies: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault(),
): WebItem {
    val isProblem = item.type == ItemType.PROBLEM
    fun text(body: String) = webText(TypstPage.htmlDocument(body, dark))
    return WebItem(
        id = item.id,
        source = listOf(item.type.label, item.reference).filter { it.isNotBlank() }.joinToString(" · "),
        title = item.title,
        status = if (isProblem) statusOf(item.marks.firstOrNull()) else null,
        opensPages = isProblem,
        interactive = !isProblem,
        statement = text(item.body),
        marks = if (!isProblem) emptyList() else item.marks.map { mark ->
            WebMark(
                id = mark.id,
                tone = mark.verdict.dbValue,
                label = mark.verdict.label,
                date = MarkDate.format(Instant.ofEpochMilli(mark.createdAt).atZone(zone)),
                feedback = mark.feedback.takeIf { it.isNotBlank() }?.let(::text),
            )
        },
        // A locked solution must not reach the page at all.
        solution = item.solution.takeIf { isProblem && item.solutionUnlockedAt > 0 && it.isNotBlank() }?.let(::text),
        stuck = !isProblem && item.body in stuckBodies,
        body = item.body,
    )
}

private val MarkDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

private fun statusOf(newest: Mark?) = when (newest?.verdict) {
    null -> WebStatus("new", "Not marked yet")
    Verdict.CORRECT -> WebStatus("correct", ProblemStatus.SOLVED.label)
    Verdict.PARTIAL, Verdict.WRONG -> WebStatus("again", ProblemStatus.TRY_AGAIN.label)
}

internal fun webText(document: String): WebText {
    val digest = MessageDigest.getInstance("SHA-256").digest("$COMPILER_VERSION\n$document".toByteArray())
    return WebText(key = digest.joinToString("") { "%02x".format(it) }, typst = document)
}

internal fun webPage(render: Int, items: List<WebItem>, column: Column, dark: Boolean, colors: Map<String, String>) = WebPage(
    render = render,
    dark = dark,
    scale = column.scale,
    column = column.widthDp,
    margin = PAGE_MARGIN_PT * column.scale,
    linesBefore = TypstPage.htmlLinesBefore,
    colors = colors,
    items = items,
)
