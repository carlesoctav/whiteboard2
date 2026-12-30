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
    2Sigma is the student's notebook on a tablet. The student reads a real textbook (PDF) and writes notes and solutions by hand. You see the handwriting as pictures. Your part is small: make quizzes, problems, reviews and short explanations, and mark the student's work.

    A notebook holds PDFs and notes. A note has a type: note, quiz, review or missing-semester. You can attach problems and explanations to any note. Each problem has its own pages for the student's work.

    Where to start:
    - "What am I working on", "look at my page": wb_context, then wb_render_page.
    - "Check my quiz" or "make a quiz": wb_quiz_context. For a review: wb_review_context. They tell you what to do next.
    - A question about the book: wb_get_source for the contents, then wb_read_source_pages.

    Rules:
    - Always look at the handwriting before you say anything about it.
    - A solution is locked until the student has made a real attempt. Don't show or quote a locked one, and don't solve the problem in the chat.
    - Take problems from the book when you can, with reference and source_page.
    - You can't change or delete handwriting.

    Texts are Typst, not LaTeX or Markdown. Math: ${'$'}x^2${'$'} in a line, ${'$'} integral_0^1 f(x) dif x ${'$'} (spaces inside the dollars) on its own line. Names have no backslash: RR, epsilon, sum_(n=1)^oo, (a)/(b), sqrt(x), "words". No packages.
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
