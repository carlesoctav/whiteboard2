package com.whiteboard2.app.course

import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.FigurePage
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

val CourseFigure.isLive: Boolean get() = kind == FigureKind.INTERACTIVE

/** An answer to a request of the web view. */
class FigureResponse(val html: String, val headers: Map<String, String>)

/**
 * Hands out the documents of the figures that are in the web page now, and nothing else.
 *
 * The code in a figure is untrusted. Each document gets an address that can't be guessed, because a
 * sandboxed frame may still navigate itself: so it can't reach another figure. Requests come from a
 * background thread.
 */
class FigureServer {
    private data class Document(val figure: CourseFigure, val colors: Map<String, String>)

    private val documents = ConcurrentHashMap<String, Document>()
    private val random = SecureRandom()

    /**
     * Replaces what can be requested by the figures of the shown page and the drawn figures of its
     * [neighbours]. Returns the address of each, by figure id. It stays the same until the figure or
     * the colors change, so a frame isn't loaded again without a reason. An interactive figure has none
     * while its page isn't shown, because it must not run then.
     */
    fun show(page: List<CourseFigure>, neighbours: List<CourseFigure>, colors: Map<String, String>): Map<String, String> {
        val wanted = (page + neighbours.filterNot { it.isLive }).map { Document(it, colors) }.distinct()
        documents.values.retainAll(wanted.toSet())
        val known = documents.entries.associate { (token, document) -> document to token }
        return wanted.associate { document ->
            val token = known[document] ?: newToken().also { documents[it] = document }
            document.figure.id to PATH + token
        }
    }

    /** Interactive figures get a new address the next time they are shown, so they start again. */
    fun stopLive() {
        documents.values.removeAll { it.figure.isLive }
    }

    fun isServed(path: String): Boolean = path.startsWith(PATH) && documents.containsKey(path.removePrefix(PATH))

    fun response(path: String): FigureResponse? {
        if (!path.startsWith(PATH)) return null
        val (figure, colors) = documents[path.removePrefix(PATH)] ?: return null
        return FigureResponse(
            html = FigurePage.document(figure, colors),
            headers = mapOf(
                "Content-Security-Policy" to policy(figure.kind),
                "X-Content-Type-Options" to "nosniff",
                "Referrer-Policy" to "no-referrer",
                "Cache-Control" to "no-store",
            ),
        )
    }

    private fun newToken(): String {
        val bytes = ByteArray(16).also(random::nextBytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Below the folder of page.html, whose policy allows frames only here. */
        const val PATH = "/course/figure/"

        /** Like the policy in [FigurePage.document], with the sandbox, which only a header can set. */
        fun policy(kind: FigureKind): String {
            val live = kind == FigureKind.INTERACTIVE
            return "sandbox${if (live) " allow-scripts" else ""}; default-src 'none'; style-src 'unsafe-inline'; " +
                (if (live) "script-src 'unsafe-inline'; " else "") +
                "base-uri 'none'; form-action 'none'"
        }
    }
}

/** A web process that ends this soon after a page opened probably ended because of that page. */
private const val SOON_MS = 10_000L

/** The figures to leave out after the web process died, so the page that ended it can be shown again. */
fun figuresToStop(shownForMs: Long, page: CoursePage?, neighbours: List<CoursePage>): Set<CourseFigure> {
    if (page == null || shownForMs > SOON_MS) return emptySet()
    val live = page.figures.filterTo(LinkedHashSet()) { it.isLive }
    return live.ifEmpty { (page.figures + neighbours.flatMap { it.figures }).toSet() }
}
