package com.whiteboard2.server.mcp

import com.whiteboard2.sync.wire.MAX_BLOB_BYTES
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import java.net.InetAddress
import java.net.URI

fun createMcpFetchClient(): HttpClient = HttpClient(CIO) { followRedirects = false }

internal suspend fun fetchPdfSafely(fetchClient: HttpClient, initialUrl: String): ByteArray {
    var currentUri = validateExternalUrl(initialUrl)
    var hops = 0
    while (true) {
        val response = fetchClient.get(currentUri.toString())
        if (response.status.value in setOf(301, 302, 303, 307, 308)) {
            require(hops < 3) { "Too many redirects while fetching source URL" }
            val location = response.headers[HttpHeaders.Location]
                ?: throw IllegalArgumentException("Redirect response missing Location header")
            currentUri = validateExternalUrl(currentUri.resolve(location).toString())
            hops++
            continue
        }
        require(response.status.value in 200..299) {
            "Failed to fetch source URL: HTTP ${response.status.value}"
        }
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        require(contentLength == null || contentLength <= MAX_BLOB_BYTES) {
            "Source exceeds maximum size of $MAX_BLOB_BYTES bytes"
        }
        return response.readRawBytes()
    }
}

internal fun validateExternalUrl(rawUrl: String): URI {
    val uri = runCatching { URI(rawUrl) }.getOrNull()
        ?: throw IllegalArgumentException("Invalid URL: $rawUrl")
    val scheme = uri.scheme?.lowercase()
    require(scheme == "http" || scheme == "https") { "url must be http:// or https://" }
    val host = uri.host?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("URL missing host: $rawUrl")
    val addresses = InetAddress.getAllByName(host)
    require(addresses.isNotEmpty()) { "Could not resolve host: $host" }
    for (addr in addresses) {
        require(!isBlockedSsrfAddress(addr)) {
            "Blocked private or non-public address for host '$host'"
        }
    }
    return uri
}

internal fun isBlockedSsrfAddress(addr: InetAddress): Boolean {
    if (addr.isLoopbackAddress ||
        addr.isAnyLocalAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress
    ) {
        return true
    }
    val bytes = addr.address
    if (bytes.size == 4) {
        return isBlockedIpv4Bytes(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF)
    }
    if (bytes.size == 16) {
        val b0 = bytes[0].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return true
        val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() &&
            bytes[11] == 0xFF.toByte()
        if (isIpv4Mapped) {
            return isBlockedIpv4Bytes(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
        }
    }
    return false
}

private fun isBlockedIpv4Bytes(b0: Int, b1: Int): Boolean =
    b0 == 0 ||
        b0 == 10 ||
        b0 == 127 ||
        (b0 == 100 && (b1 and 0xC0) == 64) ||
        (b0 == 169 && b1 == 254) ||
        (b0 == 172 && b1 in 16..31) ||
        (b0 == 192 && b1 == 168)
