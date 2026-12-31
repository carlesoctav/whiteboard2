package com.whiteboard2.ui.items

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.model.Verdict
import com.whiteboard2.typst.TypstPage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** A made up address. The app answers every request for it, or puts the files into the page itself. */
const val ITEMS_HOST = "2sigma-items.invalid"

/** The link around a statement. The page can't open it, but the app sees the tap. */
const val OPEN_QUERY = "open"

const val ITEM_FILES_URL = "https://$ITEMS_HOST"
private const val NOT_READY = "This isn't ready yet. Open the app once with internet to get it."
private const val STUCK = "This explanation is broken: its script never ends, so it was stopped. Ask the AI to fix it."

/** An item as a web view shows it. */
data class ItemPage(
    val itemId: String,
    val html: String,
    /** Only an explanation may run scripts. */
    val runsScripts: Boolean,
    /** What the AI wrote, to know an explanation whose script never ends. */
    val body: String,
)

/**
 * Makes the page of [item] from the HTML that the server made of its texts. [colors] are the app's, for page.css.
 * [isStuck] is for an explanation whose script never ended. [openHint] is under the statement of a problem.
 */
fun itemPage(
    item: Item,
    dark: Boolean,
    colors: Map<String, String>,
    isStuck: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
    openHint: String = "Tap to open your pages",
): ItemPage {
    val start = pageStart(dark, colors)
    val runsScripts = item.type == ItemType.EXPLANATION && item.bodyHtml.isNotEmpty() && !isStuck
    val html = when {
        runsScripts -> explanationHtml(item.bodyHtml, dark, start)
        item.type == ItemType.EXPLANATION -> problemHtml(dark, start, emptyList(), "<p class=\"missing\">${if (isStuck) STUCK else NOT_READY}</p>")
        else -> problemHtml(dark, start, shownTexts(item), problemBody(item, zone, openHint))
    }
    return ItemPage(item.id, html, runsScripts, item.body)
}

/** The colors under both the names that the AI knows, see [TypstPage.cssColors], and those of page.css. */
private fun pageStart(dark: Boolean, colors: Map<String, String>): String {
    val variables = (TypstPage.cssColors(dark) + colors).entries.joinToString(";") { "--${it.key}:${it.value}" }
    return "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<style>:root{color-scheme:${if (dark) "dark" else "light"};$variables}</style>"
}

/** The drawings change their colors inside this class, see TypstHtml on the server. */
private fun htmlTag(dark: Boolean) = if (dark) "<html class=\"dark\"" else "<html"

private fun explanationHtml(stored: String, dark: Boolean, start: String): String {
    val head = "$start<link rel=\"stylesheet\" href=\"$ITEM_FILES_URL/explanation.css\"><script src=\"$ITEM_FILES_URL/explanation.js\"></script>"
    val page = stored.replaceFirst("<html", htmlTag(dark))
    val at = page.indexOf("<head>").let { if (it >= 0) it + "<head>".length else page.indexOf('>') + 1 }
    return page.substring(0, at) + head + page.substring(at)
}

private fun problemHtml(dark: Boolean, start: String, texts: List<String>, body: String): String {
    val typstStyles = texts.flatMap { STYLE.findAll(it.substringBefore("</head>")).map { style -> style.value } }.distinct().joinToString("")
    return "<!DOCTYPE html>${htmlTag(dark)}><head><meta charset=\"utf-8\">$start" +
        "$typstStyles<link rel=\"stylesheet\" href=\"$ITEM_FILES_URL/page.css\"></head><body>$body</body></html>"
}

private val STYLE = Regex("<style>[\\s\\S]*?</style>")

private fun hasOpenSolution(item: Item) = item.solutionUnlockedAt > 0 && item.solution.isNotBlank()

private fun shownTexts(item: Item): List<String> =
    listOf(item.bodyHtml) + item.marks.map { it.feedbackHtml } + listOfNotNull(item.solutionHtml.takeIf { hasOpenSolution(item) })

private fun problemBody(item: Item, zone: ZoneId, openHint: String): String = buildString {
    val source = listOf(item.type.label, item.reference).filter { it.isNotBlank() }.joinToString(" · ")
    append("<p class=\"source\">").append(source.escaped()).append("</p>")
    if (item.title.isNotBlank()) append("<h1 class=\"title\">").append(item.title.escaped()).append("</h1>")
    append(
        when (item.marks.firstOrNull()?.verdict) {
            null -> status("new", "Not marked yet")
            Verdict.CORRECT -> status("correct", ProblemStatus.SOLVED.label)
            Verdict.PARTIAL, Verdict.WRONG -> status("again", ProblemStatus.TRY_AGAIN.label)
        },
    )
    append("<a class=\"statement\" draggable=\"false\" href=\"?$OPEN_QUERY\">").append(typst(item.bodyHtml))
    if (openHint.isNotEmpty()) append("<span class=\"hint\">").append(openHint.escaped()).append("</span>")
    append("</a>")

    fun mark(mark: Mark) {
        val date = MarkDate.format(Instant.ofEpochMilli(mark.createdAt).atZone(zone))
        append(status(mark.verdict.dbValue, mark.verdict.label, date))
        if (mark.feedback.isNotBlank()) append(typst(mark.feedbackHtml))
    }
    item.marks.firstOrNull()?.let {
        append("<h2 class=\"part\">Feedback</h2>")
        mark(it)
    }
    val earlier = item.marks.drop(1)
    if (earlier.isNotEmpty()) {
        append("<details><summary>").append(if (earlier.size == 1) "1 earlier mark" else "${earlier.size} earlier marks").append("</summary>")
        earlier.forEach(::mark)
        append("</details>")
    }
    // A locked solution must not reach the page at all.
    if (hasOpenSolution(item)) append("<h2 class=\"part\">Solution</h2>").append(typst(item.solutionHtml))
}

/** The inside of a page that the server made. */
private fun typst(html: String): String {
    if (html.isEmpty()) return "<p class=\"missing\">$NOT_READY</p>"
    val body = html.substring(html.indexOf('>', html.indexOf("<body")) + 1, html.lastIndexOf("</body>"))
    // A link in a link would end the outer one, and it couldn't open anything here.
    val withoutLinks = DRAWING_OR_LINK.replace(body) {
        when {
            it.value.startsWith("<svg") -> it.value
            it.value.startsWith("</") -> "</span>"
            else -> "<span class=\"link\">"
        }
    }
    return "<div class=\"typst\">$withoutLinks</div>"
}

private val DRAWING_OR_LINK = Regex("<svg\\b[\\s\\S]*?</svg>|</a>|<a(?:\\s(?:[^>\"]|\"[^\"]*\")*)?>")

private val MarkDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

private fun status(tone: String, label: String, date: String = ""): String =
    "<p class=\"status $tone\"><svg viewBox=\"0 0 24 24\" aria-hidden=\"true\"><path d=\"${ICONS.getValue(tone)}\"/></svg>" +
        "<span>$label</span>${if (date.isEmpty()) "" else "<span class=\"date\">${date.escaped()}</span>"}</p>"

private val ICONS = mapOf(
    "new" to "M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16z",
    "correct" to "M4.5 12.5l5 5l10-11",
    "partial" to "M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16zM8 12h8",
    "wrong" to "M6 6l12 12M18 6l-12 12",
    "again" to "M19 12a7 7 0 1 1-2.2-5.1M19 3.5v4.5h-4.5",
)

private fun String.escaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
