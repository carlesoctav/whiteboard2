package com.whiteboard2.desktop.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.whiteboard2.sync.DEFAULT_SOURCE_HTTP_PORT
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

class PdfHttpServer(
    private val pdfsDir: File,
    private val onPdfTransferStarted: (sha256: String) -> Unit,
    private val onPdfReceived: (sha256: String) -> Unit,
    private val port: Int = DEFAULT_SOURCE_HTTP_PORT,
) {
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pdf-http-server").apply { isDaemon = true }
    }
    private var server: HttpServer? = null

    fun start() {
        val http = HttpServer.create(InetSocketAddress("0.0.0.0", port), 0)
        http.executor = executor
        http.createContext("/pdf/") { exchange -> handle(exchange) }
        http.start()
        server = http
    }

    fun stop(delaySeconds: Int = 0) {
        server?.stop(delaySeconds)
        server = null
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val sha256 = exchange.requestURI.path.removePrefix("/pdf/")
            if (!SHA256_REGEX.matches(sha256)) {
                exchange.sendResponseHeaders(400, -1)
                return
            }
            when (exchange.requestMethod) {
                "HEAD" -> {
                    val code = if (File(pdfsDir, "$sha256.pdf").isFile) 200 else 404
                    exchange.sendResponseHeaders(code, -1)
                }
                "PUT" -> {
                    pdfsDir.mkdirs()
                    onPdfTransferStarted(sha256)
                    val tmp = File(pdfsDir, "$sha256.pdf.tmp")
                    val target = File(pdfsDir, "$sha256.pdf")
                    try {
                        exchange.requestBody.use { input ->
                            tmp.outputStream().buffered().use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        }
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                        exchange.sendResponseHeaders(200, -1)
                        onPdfReceived(sha256)
                    } catch (t: Throwable) {
                        tmp.delete()
                        throw t
                    }
                }
                else -> exchange.sendResponseHeaders(405, -1)
            }
        } finally {
            exchange.close()
        }
    }
}
