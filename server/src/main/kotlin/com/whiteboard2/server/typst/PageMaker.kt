package com.whiteboard2.server.typst

import com.whiteboard2.model.ItemType
import com.whiteboard2.server.sync.VaultMirrorProjector
import com.whiteboard2.sync.wire.WbOpPayload
import org.slf4j.LoggerFactory

/**
 * Makes the pages of texts that have none, which are from before the server made them, and sends them to the tablet.
 * A text that doesn't compile stays without one, and the tablet says so in its place.
 */
class PageMaker(private val mirror: VaultMirrorProjector, private val typst: TypstChecker) {
    private val log = LoggerFactory.getLogger(PageMaker::class.java)

    /** Returns how many items got a page. */
    suspend fun makeMissing(vaultId: String): Int {
        if (typst.version() == null || mirror.mirrorDbFile(vaultId) == null) return 0
        var made = 0
        for (item in mirror.read(vaultId) { it.itemsWithoutHtml() }) {
            suspend fun page(name: String, text: String, html: String): String {
                if (text.isBlank() || html.isNotEmpty()) return html
                return try {
                    typst.check(name, text, withPreview = false, mayLoseParts = true).html
                } catch (e: TypstException) {
                    log.warn("The {} of '{}' ({}) can't be shown: {}", name, item.title, item.id, e.message)
                    ""
                }
            }
            val body = page("body", item.body, item.bodyHtml)
            val solution = page("solution", item.solution, item.solutionHtml)
            val feedback = item.marks.associate { it.id to page("feedback", it.feedback, it.feedbackHtml) }
            val sent = mirror.change(vaultId, notebookId = "") { read ->
                // The AI may have changed it in the meantime, and then it has a page.
                val now = read.item(item.id)
                if (now == null) emptyList() else buildList {
                    val new = now.copy(
                        bodyHtml = if (now.body == item.body) now.bodyHtml.ifEmpty { body } else now.bodyHtml,
                        solutionHtml = if (now.solution == item.solution) now.solutionHtml.ifEmpty { solution } else now.solutionHtml,
                    )
                    if (new != now) add(WbOpPayload.PutItem(new.copy(marks = emptyList())))
                    if (now.type == ItemType.PROBLEM) for (mark in now.marks) {
                        val html = feedback[mark.id].orEmpty()
                        if (mark.feedbackHtml.isEmpty() && html.isNotEmpty()) add(WbOpPayload.AddMark(mark.copy(feedbackHtml = html)))
                    }
                }
            }
            if (sent.isNotEmpty()) made += 1
        }
        if (made > 0) log.info("Made the pages of {} items", made)
        return made
    }
}
