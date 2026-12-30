package com.whiteboard2.desktop.cli

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.sync.InternetSyncClient
import com.whiteboard2.desktop.sync.InternetSyncConfig
import com.whiteboard2.server.mcp.createMcpFetchClient
import com.whiteboard2.server.mcp.mcpInstructions
import com.whiteboard2.server.mcp.registerWb2McpTools
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.MirrorMeta
import com.whiteboard2.sync.wire.SourceOpEnvelope
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection

private const val LOCAL_VAULT_ID = "local"
private const val SYNC_PULL_TIMEOUT_SECONDS = 5L

/**
 * Local desktop [MirrorAccess] backed by `~/.local/share/whiteboard2/`:
 * - When paired with Internet Sync, reads `devices/<vault_id>.db`.
 * - Otherwise reads the last mirrored tablet DB if present, or `local.db`.
 */
internal class LocalDesktopMirrorAccess(
    private val rootDir: Path,
    private val configProvider: () -> InternetSyncConfig?,
) : MirrorAccess {

    private val pdfsDir: Path = rootDir.resolve("pdfs")
    private val imagesDir: Path = rootDir.resolve("images")

    override fun defaultVaultId(): String = configProvider()?.vaultId ?: LOCAL_VAULT_ID

    override fun getMirrorMeta(vaultId: String): MirrorMeta {
        val cfg = configProvider()
        val dbFile = mirrorDbFile(vaultId)
        return MirrorMeta(
            tenantId = LOCAL_VAULT_ID,
            vaultId = cfg?.vaultId ?: vaultId,
            writerDeviceId = cfg?.writerDeviceId?.takeIf { it.isNotBlank() },
            writerDeviceName = cfg?.writerDeviceName?.takeIf { it.isNotBlank() }
                ?: cfg?.writerDeviceId?.takeIf { it.isNotBlank() }
                ?: "local",
            writerEpoch = cfg?.writerEpoch ?: 0L,
            syncSeq = cfg?.lastSeq ?: 0L,
            sourceSeq = cfg?.lastSourceSeq ?: 0L,
            lastSyncedAt = dbFile?.lastModified() ?: 0L,
            writerOnline = false,
        )
    }

    override fun mirrorDbFile(vaultId: String): File? {
        val cfg = configProvider()
        if (cfg != null) {
            return DesktopWhiteboardStore.deviceFile(rootDir, cfg.vaultId)
                .toFile()
                .takeIf { it.isFile }
        }
        val localFile = rootDir.resolve("local.db").toFile()
        if (vaultId != LOCAL_VAULT_ID) {
            val namedMirror = DesktopWhiteboardStore.deviceFile(rootDir, vaultId).toFile()
            if (namedMirror.isFile) return namedMirror
        }
        DesktopWhiteboardStore.openReadOnly(root = rootDir).use { ro ->
            val deviceFile = ro.device?.file?.toFile()
            if (deviceFile != null && deviceFile.isFile) return deviceFile
        }
        return localFile.takeIf { it.isFile }
    }

    override fun openReadOnlyConnection(vaultId: String): Connection {
        val file = mirrorDbFile(vaultId) ?: throw IllegalStateException("No notes found under $rootDir")
        return WorkspaceDb.openForReading(file.toPath())
    }

    override fun resolveBlobFile(tenantId: String, sha256: String): File? {
        val pdf = pdfsDir.resolve("$sha256.pdf").toFile()
        if (pdf.isFile) return pdf
        val img = imagesDir.resolve("$sha256.png").toFile()
        if (img.isFile) return img
        return null
    }

    override fun putBlobBytes(tenantId: String, sha256: String, contentType: String, bytes: ByteArray): File {
        val target = if (contentType.startsWith("image/")) {
            Files.createDirectories(imagesDir)
            imagesDir.resolve("$sha256.png")
        } else {
            Files.createDirectories(pdfsDir)
            pdfsDir.resolve("$sha256.pdf")
        }
        val tmp = target.resolveSibling("${target.fileName}.tmp-${System.nanoTime()}")
        Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return target.toFile()
    }

    override fun appendCreateNotebookSourceOp(
        vaultId: String,
        notebookId: String,
        name: String,
        colorHex: String,
        origin: String,
    ): SourceOpEnvelope {
        throw IllegalStateException("Not paired with a 2Sigma server. Run 'wb sync join <token>' first.")
    }

    override fun appendAttachSourceOp(
        vaultId: String,
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String,
        origin: String,
        externalSourceId: String,
        externalUrl: String,
    ): SourceOpEnvelope {
        throw IllegalStateException("Not paired with a 2Sigma server. Run 'wb sync join <token>' first.")
    }
}

fun runStdioMcp(rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT, env: Map<String, String> = System.getenv()) {
    // Capture real stdout exclusively for JSON-RPC frames; redirect System.out -> System.err
    // so accidental prints or library logs can never corrupt the MCP stdio stream.
    val protocolOut = System.out
    System.setOut(System.err)
    val hub = try {
        if (HubClient.hasToken(env)) HubClient.fromSettings(env, rootDir) else null
    } catch (e: CliException) {
        System.err.println(e.message)
        null
    }
    runBlocking {
        serveStdioMcp(
            input = System.`in`,
            output = protocolOut,
            rootDir = rootDir,
            hub = hub,
        )
    }
}

/** With [hub], the server's tools that aren't local, such as those that add problems, are passed on to it. */
internal suspend fun serveStdioMcp(
    input: InputStream,
    output: OutputStream,
    rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT,
    beforeReadSync: (suspend () -> String?)? = null,
    hub: HubClient? = null,
) {
    val cacheRoot = rootDir.resolve("mcp-cache").toFile().apply { mkdirs() }
    val rendersDir = rootDir.resolve("mcp-renders").toFile().apply { mkdirs() }
    val fetchClient = createMcpFetchClient()

    val mirrorAccess = LocalDesktopMirrorAccess(
        rootDir = rootDir,
        configProvider = { InternetSyncClient.loadConfig(rootDir) },
    )
    val renderer = Wb2Renderer(mirrorAccess = mirrorAccess, cacheRoot = cacheRoot)
    val sourceInspector = SourceInspector(cacheRoot = cacheRoot)

    val readSyncHook: suspend () -> String? = beforeReadSync ?: {
        val cfg = InternetSyncClient.loadConfig(rootDir)
        if (cfg != null) {
            withContext(Dispatchers.IO) {
                try {
                    val store = DesktopWhiteboardStore(rootDir)
                    try {
                        InternetSyncClient(store = store, rootDir = rootDir).use { client ->
                            client.pullOnce(
                                downloadBaselineIfMissing = true,
                                timeoutSeconds = SYNC_PULL_TIMEOUT_SECONDS,
                            )
                        }
                    } finally {
                        store.device?.close()
                        store.local.close()
                    }
                    null
                } catch (e: Exception) {
                    "Incremental sync failed (serving local mirror): ${e.message ?: e.javaClass.simpleName}"
                }
            }
        } else {
            null
        }
    }

    val hubTools = hub?.let { withContext(Dispatchers.IO) { readHubTools(it) } }.orEmpty()

    val server = Server(
        serverInfo = Implementation(name = "whiteboard2-mcp", version = "2.0.0", title = "2Sigma"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
        instructions = mcpInstructions(canWrite = hubTools.any { it.name == "wb_problem_add" }),
    ).apply {
        registerWb2McpTools(
            vaultId = mirrorAccess.defaultVaultId(),
            mirrorAccess = mirrorAccess,
            renderer = renderer,
            sourceInspector = sourceInspector,
            fetchClient = fetchClient,
            outputFileBuilder = { sourceFile, filename ->
                val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val dest = File(rendersDir, safeName)
                val tmp = File(rendersDir, "$safeName.tmp-${System.nanoTime()}")
                sourceFile.copyTo(tmp, overwrite = true)
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                dest
            },
            beforeReadSync = readSyncHook,
            allowLocalPaths = true,
            onCreateNotebook = { _, notebookId, name, colorHex ->
                withContext(Dispatchers.IO) {
                    val store = DesktopWhiteboardStore(rootDir)
                    try {
                        InternetSyncClient(store = store, rootDir = rootDir).use { client ->
                            client.createRemoteNotebook(notebookId, name, colorHex)
                        }
                    } finally {
                        store.device?.close()
                        store.local.close()
                    }
                }
            },
            onAttachSource = { _, notebookId, sha256, filename, pageCount, kind, bytes, externalUrl ->
                withContext(Dispatchers.IO) {
                    val store = DesktopWhiteboardStore(rootDir)
                    try {
                        InternetSyncClient(store = store, rootDir = rootDir).use { client ->
                            val (env, localPath) = client.attachRemoteSource(
                                notebookId = notebookId,
                                sha256 = sha256,
                                filename = filename,
                                pageCount = pageCount,
                                kind = kind,
                                bytes = bytes,
                                externalUrl = externalUrl,
                            )
                            env to localPath.toFile()
                        }
                    } finally {
                        store.device?.close()
                        store.local.close()
                    }
                }
            },
        )
        for (tool in hubTools.filter { it.name !in tools }) {
            addTool(tool) { request -> callHub(hub!!, request) }
        }
    }

    val done = CompletableDeferred<Unit>()
    val transport = StdioServerTransport(
        input.asSource().buffered(),
        output.asSink().buffered(),
    ) {}
    try {
        server.onClose { done.complete(Unit) }
        val session = server.createSession(transport)
        session.onClose { done.complete(Unit) }
        done.await()
    } finally {
        runCatching { transport.close() }
        runCatching { server.close() }
        runCatching { fetchClient.close() }
    }
}

/** Without the server the local tools still work. */
private fun readHubTools(hub: HubClient): List<Tool> = try {
    hub.listTools().map { McpJson.decodeFromJsonElement(Tool.serializer(), it) }
} catch (e: CliException) {
    System.err.println(e.message)
    emptyList()
}

private suspend fun callHub(hub: HubClient, request: CallToolRequest): CallToolResult = try {
    val result = withContext(Dispatchers.IO) { hub.callTool(request.name, request.arguments ?: JsonObject(emptyMap())) }
    McpJson.decodeFromJsonElement(CallToolResult.serializer(), result)
} catch (e: CliException) {
    CallToolResult(content = listOf(TextContent("Error: ${e.message}")), isError = true)
}
