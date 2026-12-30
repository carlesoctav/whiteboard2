package com.whiteboard2.server.mcp

import com.whiteboard2.server.oauth.McpAuthenticator
import com.whiteboard2.server.oauth.McpPrincipal
import com.whiteboard2.server.oauth.SCOPE_WRITE
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.VaultMirrorProjector
import com.whiteboard2.server.typst.TypstChecker
import com.whiteboard2.sync.wire.SourceOpEnvelope
import io.ktor.client.HttpClient
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import java.io.File

/** What a chat AI is told before it sees the tools. */
fun mcpInstructions(canWrite: Boolean): String = """
    2Sigma is the student's notebook on a tablet. The student reads a real textbook (PDF) and writes notes and solutions by hand. You see the handwriting as pictures. Your job is to make quizzes, problems, reviews and explanations (static or interactive), and mark the student's work.

    A notebook holds PDFs, notes, problems and explanations. A note has a type: note, quiz, review or missing-semester. A problem or explanation (an item) belongs to one notebook, and any of its notes can have it, several at once and in any order. So first add the items to the notebook (`wb_problem_add`, `wb_explanation_add`), then make the note with them (`wb_create_note` with `items`), or put them into one that exists (`wb_item_place`). The student sees every problem of the notebook in its list of problems, and an explanation only in a note. Each problem has its own pages for the student's work, which are the same in all its notes.

    Where to start:
    - "What am I working on", "look at my page": wb_context, then wb_render_page.
    - "Check my quiz" or "make a quiz": wb_quiz_context. For a review: wb_review_context. They tell you what to do next.
    - A question about the book: wb_get_source for the contents, then wb_read_source_pages.

    Rules:
    - Always look at the handwriting before you say anything about it.
    - A solution is locked until the student has made a real attempt. Don't show or quote a locked one, and don't solve the problem in the chat.
    - Take problems from the book when you can, with reference and source_page.
    - You can't change or delete handwriting.

    Typst to HTML rendering:
    You write every problem, solution, mark and explanation in Typst. The server turns it into HTML once (`typst compile --format html --features html`), and the tablet keeps that and shows it strictly offline — no external URLs, CDNs, or `@preview`/`@local` packages.
    - Typst math (NOT LaTeX or Markdown): `${'$'}x^2${'$'}` inline, `${'$'} integral_0^1 f(x) dif x ${'$'}` (spaces inside `${'$'}`) on its own line -> native MathML. Names have no backslash: `RR`, `epsilon`, `sum_(n=1)^oo`, `(a)/(b)`, `sqrt(x)`, `"words"`. Use `#html.frame(...)` to embed Typst vector graphics/diagrams as inline SVG.
    - Outside `#html.frame`, `#text(fill: ...)` does nothing. For colored words use `#html.elem("span", attrs: (style: "color:var(--accent)"))[...]`.
    - Shapes and layout (`line`, `rect`, `circle`, `curve`, `grid`, `align`, `place`) only work inside `#html.frame`. The student switches between dark and light mode, and drawings follow by themselves: leave the color out, or use `rgb(fg)`, `rgb(muted)`, `rgb(accent)`. Never black or white.
    - Adding or editing returns a picture of the text in dark mode. Look at it, and fix what is wrong. Buttons, inputs and canvases are only boxes with their names in it, and scripts don't run.
    - Problems (`wb_problem_add`, `wb_problem_edit`): structured (`title`, `body`, `solution`, marks). Keep them clean static Typst math + `#html.frame(...)` diagrams; scripts don't run in problems, and a tap on one opens the student's pages.
    - Explanations (`wb_explanation_add`, `wb_explanation_edit`): full freedom! Write static Typst explanations OR rich interactive HTML/CSS/JS widgets, games, calculators, graphs, and simulations right inside the tablet note using `#html.elem(...)` + `${'$'}...${'$'}` MathML + `#html.frame(...)`.
    - Interactive Typst HTML syntax:
      - `#html.elem("style", "...")` and `#html.elem("script", "...")` — MUST pass CSS/JS as a Typst string (`"..."`) or raw `.text` (e.g. ```` ```js ... ```.text ````), NEVER `[...]` content blocks (content blocks turn quotes into smart quotes and parse `#`/`${'$'}`).
      - DOM elements: `#html.elem("button", attrs: (id: "b"))[Click]`, `#html.elem("canvas", attrs: (id: "c", width: "400", height: "240"))[]`.
      - Colors that follow the student's dark or light mode: `var(--bg)`, `var(--fg)`, `var(--surface)`, `var(--muted)`, `var(--accent)`, `var(--border)` in CSS and scripts, and `rgb(fg)`, `rgb(muted)` and so on inside `#html.frame`.
      - Short interactive example:
        #html.elem("style", ".btn{background:var(--accent);color:var(--bg);border:0;padding:6px 12px;border-radius:6px}")
        Let ${'$'}f(x) = x^2${'$'}. #html.elem("button", attrs: (id: "b", class: "btn"))[Step] #html.elem("span", attrs: (id: "out"))[0]
        #html.elem("script", ```js
        let n = 0;
        document.getElementById("b").onclick = () => { document.getElementById("out").textContent = ++n; };
        ```.text)
""".trimIndent() + if (canWrite) "" else "\n\nThis connection can only read: it has no tools that add, change or mark."

/**
 * Registers the tools. Without [send] there are none that change notes and problems. [canWrite] is
 * false for a client that may only read.
 */
fun Server.registerWb2McpTools(
    vaultId: String,
    mirrorAccess: MirrorAccess,
    renderer: Wb2Renderer,
    sourceInspector: SourceInspector,
    fetchClient: HttpClient,
    mediaUrlSigner: ((file: File, contentType: String, filename: String) -> String)? = null,
    outputFileBuilder: ((file: File, filename: String) -> File)? = null,
    beforeReadSync: (suspend () -> String?)? = null,
    allowLocalPaths: Boolean = false,
    onCreateNotebook: (suspend (vaultId: String, notebookId: String, name: String, colorHex: String) -> SourceOpEnvelope)? = null,
    onAttachSource: (suspend (
        vaultId: String,
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String,
        bytes: ByteArray,
        externalUrl: String,
    ) -> Pair<SourceOpEnvelope, File?>)? = null,
    typst: TypstChecker = TypstChecker(),
    canWrite: Boolean = true,
    send: SendChange? = null,
) {
    val context = ToolContext(
        vaultId, mirrorAccess, renderer, sourceInspector, typst,
        allowLocalPaths, beforeReadSync, mediaUrlSigner, outputFileBuilder,
    )
    registerNotebookTools(context)
    registerSourceTools(context)
    registerItemTools(context)
    registerReviewTools(context)
    if (canWrite) {
        registerCreateNotebook(context) { id, name, color ->
            onCreateNotebook?.invoke(vaultId, id, name, color) ?: mirrorAccess.appendCreateNotebookSourceOp(vaultId, id, name, color)
        }
        registerAddSource(context, fetchClient) { new ->
            onAttachSource?.invoke(vaultId, new.notebook.id, new.sha256, new.filename, new.pageCount, "pdf", new.bytes, new.url) ?: run {
                val file = mirrorAccess.putBlobBytes(mirrorAccess.getMirrorMeta(vaultId).tenantId, new.sha256, "application/pdf", new.bytes)
                mirrorAccess.appendAttachSourceOp(
                    vaultId, new.notebook.id, new.sha256, new.filename, new.pageCount, externalUrl = new.url,
                ) to file
            }
        }
    }
    if (canWrite && send != null) {
        registerCreateNote(context, send)
        registerItemChanges(context, send)
    }
}

class Wb2McpServer(
    private val mirror: VaultMirrorProjector,
    private val renderer: Wb2Renderer,
    private val sourceInspector: SourceInspector,
    private val authenticator: McpAuthenticator,
    httpClient: HttpClient = createMcpFetchClient(),
    private val typst: TypstChecker = TypstChecker(),
) : AutoCloseable {
    private val fetchClient: HttpClient = httpClient.config { followRedirects = false }

    fun installRoutes(route: Route) {
        val transportConfig = StreamableHttpServerTransport.Configuration(
            enableJsonResponse = true,
            enableDnsRebindingProtection = false,
        )

        route.post("/mcp") {
            val principal = authenticator.authenticateMcp(call) ?: return@post
            val transport = StreamableHttpServerTransport(transportConfig).apply {
                setSessionIdGenerator(null)
            }
            val server = buildMcpServer(principal)
            val session = server.createSession(transport)
            try {
                transport.handlePostRequest(null, call)
            } finally {
                runCatching { session.close() }
                runCatching { transport.close() }
            }
        }

        route.get("/mcp") {
            authenticator.authenticateMcp(call) ?: return@get
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respond(HttpStatusCode.MethodNotAllowed, "Stateless Streamable HTTP MCP server: use POST /mcp")
        }

        route.delete("/mcp") {
            authenticator.authenticateMcp(call) ?: return@delete
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respond(HttpStatusCode.MethodNotAllowed, "Stateless Streamable HTTP MCP server: sessions are not used")
        }
    }

    private fun buildMcpServer(principal: McpPrincipal): Server {
        val vaultId = principal.vaultId
        val canWrite = SCOPE_WRITE in principal.scopes
        return Server(
            serverInfo = Implementation(name = "whiteboard2-mcp", version = "2.0.0", title = "2Sigma"),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                ),
            ),
            instructions = mcpInstructions(canWrite),
        ).apply {
            registerWb2McpTools(
                vaultId = vaultId,
                mirrorAccess = mirror,
                renderer = renderer,
                sourceInspector = sourceInspector,
                fetchClient = fetchClient,
                mediaUrlSigner = { file, contentType, filename ->
                    authenticator.signMediaUrl(file, contentType, filename)
                },
                typst = typst,
                canWrite = canWrite,
                send = { notebookId, make -> mirror.change(vaultId, notebookId, make) },
            )
        }
    }

    override fun close() {
        fetchClient.close()
    }
}
