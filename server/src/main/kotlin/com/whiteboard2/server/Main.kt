package com.whiteboard2.server

import com.whiteboard2.server.mcp.Wb2McpServer
import com.whiteboard2.server.oauth.OAuth2Server
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.ServerConfig
import com.whiteboard2.server.sync.SyncCliBootstrap
import com.whiteboard2.server.sync.SyncRouteOptions
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.server.sync.installSyncRoutes
import com.whiteboard2.server.typst.PageMaker
import com.whiteboard2.server.typst.TypstChecker
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

@Serializable
data class HealthzResponse(
    val status: String,
    val service: String,
    val writerEpoch: Long,
    val syncSeq: Long,
    val sourceSeq: Long,
    val writerOnline: Boolean,
)

@OptIn(ExperimentalSerializationApi::class)
fun Application.configureWb2Server(
    syncService: SyncService,
    oauth: OAuth2Server,
    mcpServer: Wb2McpServer,
    syncRouteOptions: SyncRouteOptions = SyncRouteOptions(),
) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false })
    }
    install(CORS) {
        anyHost()
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.Accept)
        allowHeader("Mcp-Session-Id")
        allowHeader("MCP-Protocol-Version")
        exposeHeader("Mcp-Session-Id")
        exposeHeader("MCP-Protocol-Version")
    }
    routing {
        get("/healthz") {
            val meta = syncService.mirrorAccess.getMirrorMeta(syncService.mirrorAccess.defaultVaultId())
            call.respond(
                HealthzResponse(
                    status = "ok",
                    service = "wb2-server",
                    writerEpoch = meta.writerEpoch,
                    syncSeq = meta.syncSeq,
                    sourceSeq = meta.sourceSeq,
                    writerOnline = meta.writerOnline,
                ),
            )
        }
        installSyncRoutes(syncService, syncRouteOptions)
        oauth.installRoutes(this)
        mcpServer.installRoutes(this)
    }
}

fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    if (args.isNotEmpty() && args[0] == "setup") {
        println(SyncCliBootstrap.runSetupCommand(args.drop(1)))
        return
    }
    if (args.isNotEmpty() && args[0] == "invite") {
        SyncCliBootstrap.runInviteCommand(args.drop(1))
        return
    }

    val config = ServerConfig.fromEnv()
    val syncService = SyncService.open(config)
    val renderer = Wb2Renderer(syncService.mirrorAccess, config.cacheDir)
    val sourceInspector = SourceInspector(config.cacheDir)
    val oauth = OAuth2Server(
        dataDir = config.dataDir,
        publicOrigin = config.publicOrigin,
        adminPassword = config.adminPassword,
        mcpPat = config.mcpPat,
        hmacSecret = config.hmacSecret,
        defaultTenantId = config.defaultTenantId,
        defaultVaultId = config.defaultVaultId,
    )
    val typst = TypstChecker(config.typstBinary).apply { logVersion() }
    val mcpServer = Wb2McpServer(syncService.projector, renderer, sourceInspector, oauth, typst = typst)

    val pageMaker = PageMaker(syncService.projector, typst)
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    fun makePages(vaultId: String) = background.launch {
        try {
            pageMaker.makeMissing(vaultId)
        } catch (e: Exception) {
            LoggerFactory.getLogger(PageMaker::class.java).warn("Couldn't make the missing pages", e)
        }
    }
    syncService.onBaseline = { makePages(it) }
    makePages(config.defaultVaultId)

    Runtime.getRuntime().addShutdownHook(Thread {
        background.cancel()
        mcpServer.close()
        oauth.close()
        syncService.close()
    })

    embeddedServer(CIO, host = config.bindHost, port = config.bindPort) {
        configureWb2Server(syncService, oauth, mcpServer)
    }.start(wait = true)
}
