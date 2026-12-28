package com.whiteboard2.app.agent

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private const val MAX_HEADER_BYTES = 64 * 1024
private const val MAX_BODY_BYTES = 1024 * 1024
private const val HEADER_TIMEOUT_MS = 15_000

internal fun randomSecret(): String =
    ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

/** Accepts connections from this device only. Other apps can connect too, so each request needs a secret. */
internal abstract class LocalServer(name: String) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    protected val port: Int get() = server.localPort

    init {
        thread(name = name, isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break // closed
                }
                connections += socket
                thread(name = "$name-connection", isDaemon = true) {
                    try {
                        socket.use(::serve)
                    } catch (_: IOException) {
                        // The other side is gone.
                    } finally {
                        connections -= socket
                    }
                }
            }
        }
    }

    protected abstract fun serve(socket: Socket)

    override fun close() {
        server.close()
        for (socket in connections) socket.close()
    }
}

private class RequestHead(val method: String, val target: String, val headers: Map<String, String>)

private fun readHead(input: InputStream): RequestHead? {
    val text = StringBuilder()
    while (!text.endsWith("\r\n\r\n")) {
        val byte = input.read()
        if (byte < 0 || text.length > MAX_HEADER_BYTES) return null
        text.append(byte.toChar())
    }
    val lines = text.trim().split("\r\n")
    val (method, target) = lines[0].split(' ').takeIf { it.size == 3 } ?: return null
    val headers = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
    return RequestHead(method, target, headers)
}

private fun Socket.respond(status: String, body: ByteArray = ByteArray(0), header: String? = null) {
    val head = buildString {
        append("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n")
        if (header != null) append("$header\r\n")
        append("\r\n")
    }
    getOutputStream().apply { write(head.toByteArray() + body); flush() }
}

private fun isSame(given: String?, expected: String): Boolean =
    MessageDigest.isEqual(given.orEmpty().toByteArray(), expected.toByteArray())

/**
 * agy looks up host names in /etc/resolv.conf, which Android does not have. As a proxy the app connects for
 * it. The traffic stays encrypted between agy and Google. Hosts that are not in [allowedDomains] are refused.
 */
internal class ConnectProxy(private val allowedDomains: List<String> = GOOGLE_DOMAINS) : LocalServer("agent-proxy") {
    private val secret = randomSecret()
    private val authorization = "Basic " + Base64.getEncoder().encodeToString("agy:$secret".toByteArray())
    val url: String get() = "http://agy:$secret@127.0.0.1:$port"

    override fun serve(socket: Socket) {
        socket.soTimeout = HEADER_TIMEOUT_MS
        val head = readHead(socket.getInputStream()) ?: return
        if (!isSame(head.headers["proxy-authorization"], authorization)) {
            return socket.respond("407 Proxy Authentication Required", header = "Proxy-Authenticate: Basic")
        }
        val host = head.target.substringBeforeLast(':')
        val port = head.target.substringAfterLast(':').toIntOrNull()
        if (head.method != "CONNECT" || port != 443 || allowedDomains.none { host == it || host.endsWith(".$it") }) {
            return socket.respond("403 Forbidden")
        }
        val remote = try {
            Socket(host, port)
        } catch (_: IOException) {
            return socket.respond("502 Bad Gateway")
        }
        remote.use {
            socket.soTimeout = 0
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            val answers = thread(name = "agent-proxy-answers", isDaemon = true) { pipe(remote, socket) }
            pipe(socket, remote)
            answers.join()
        }
    }

    private fun pipe(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream(), 1 shl 14)
            to.shutdownOutput()
        } catch (_: IOException) {
            from.close()
            to.close()
        }
    }

    private companion object {
        val GOOGLE_DOMAINS = listOf("googleapis.com", "googleusercontent.com", "accounts.google.com", "antigravity.google")
    }
}

/** An HTTP server for one MCP client. [answer] gets a JSON-RPC message, and returns null if it needs no answer. */
internal class McpHttpServer(private val answer: (String) -> String?) : LocalServer("agent-mcp") {
    private val secret = randomSecret()
    val url: String get() = "http://127.0.0.1:$port/mcp"
    val authorization: String = "Bearer $secret"

    override fun serve(socket: Socket) {
        socket.soTimeout = HEADER_TIMEOUT_MS
        val input = socket.getInputStream()
        val head = readHead(input) ?: return
        if (!isSame(head.headers["authorization"], authorization)) return socket.respond("401 Unauthorized")
        if (head.method != "POST") return socket.respond("405 Method Not Allowed")
        val length = head.headers["content-length"]?.toIntOrNull() ?: return socket.respond("411 Length Required")
        if (length !in 0..MAX_BODY_BYTES) return socket.respond("413 Content Too Large")
        val body = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val read = input.read(body, filled, length - filled)
            if (read < 0) return
            filled += read
        }
        val reply = answer(body.decodeToString()) ?: return socket.respond("202 Accepted")
        socket.respond("200 OK", reply.toByteArray(), "Content-Type: application/json")
    }
}
