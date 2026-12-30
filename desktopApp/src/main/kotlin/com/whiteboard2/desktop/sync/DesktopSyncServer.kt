package com.whiteboard2.desktop.sync

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.whiteboard2.sync.DEFAULT_SOURCE_HTTP_PORT
import com.whiteboard2.sync.DEFAULT_SYNC_PORT
import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.WHITEBOARD_PROTOCOL_VERSION
import org.java_websocket.WebSocket
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer

private class Peer(val deviceId: String, val deviceName: String)

/** Why a connection was closed. */
private class Refusal(val message: String)

/**
 * A tablet sends its hello, then its whole database, then its changes one by one. Changes count only from
 * the tablet whose database was accepted last: they are about pages of that database.
 *
 * [onDatabase] throws to refuse a database. Its message is shown to the user.
 */
class DesktopSyncServer(
    private val onDatabase: (deviceId: String, deviceName: String, dbBytes: ByteArray) -> Unit,
    private val onSyncMessage: (SyncMessage) -> Unit,
    private val onState: (SyncConnectionState) -> Unit,
    port: Int = DEFAULT_SYNC_PORT,
) : WebSocketServer(InetSocketAddress("0.0.0.0", port)) {

    @Volatile
    private var mirrored: WebSocket? = null

    init {
        isTcpNoDelay = true
        isReuseAddr = true
        connectionLostTimeout = 20
    }

    override fun onStart() = onState(SyncConnectionState.Disconnected())

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        onState(SyncConnectionState.Connecting(conn.remoteSocketAddress.toString()))
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        if (conn === mirrored) mirrored = null
        if (connections.isEmpty()) onState(SyncConnectionState.Disconnected((conn.getAttachment<Any>() as? Refusal)?.message))
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        onState(SyncConnectionState.Disconnected(ex.message))
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val peer = conn.getAttachment<Any>() as? Peer ?: return
        val bytes = ByteArray(message.remaining()).also { message.get(it) }
        val previous = mirrored
        mirrored = conn
        try {
            onDatabase(peer.deviceId, peer.deviceName, bytes)
        } catch (e: Exception) {
            if (mirrored === conn) mirrored = previous
            refuse(conn, e.message ?: "The notes from \"${peer.deviceName}\" can't be read")
        }
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val msg = try {
            ProtocolJson.decodeFromString(SyncMessage.serializer(), message)
        } catch (e: IllegalArgumentException) {
            // Another version has other messages. A tablet of this version doesn't send these.
            if (conn.getAttachment<Any>() is Peer) throw e
            return
        }
        when (msg) {
            is SyncMessage.Hello -> welcome(conn, msg)
            is SyncMessage.Ping -> send(conn, SyncMessage.Pong(msg.ts))
            else -> if (conn === mirrored) onSyncMessage(msg)
        }
    }

    private fun welcome(conn: WebSocket, hello: SyncMessage.Hello) {
        send(conn, SyncMessage.Hello(deviceName = computerName()))
        when {
            hello.protocolVersion < WHITEBOARD_PROTOCOL_VERSION ->
                refuse(conn, "\"${hello.deviceName}\" has an older version of the app. Update it to 2Sigma, then connect again.")
            hello.protocolVersion > WHITEBOARD_PROTOCOL_VERSION ->
                refuse(conn, "\"${hello.deviceName}\" has a newer version of 2Sigma. Update 2Sigma on this computer.")
            else -> {
                conn.setAttachment(Peer(hello.deviceId.ifBlank { hello.deviceName }, hello.deviceName))
                onState(SyncConnectionState.Connected(conn.remoteSocketAddress.toString(), hello.deviceName))
            }
        }
    }

    private fun refuse(conn: WebSocket, message: String) {
        conn.setAttachment(Refusal(message))
        var reason = message
        while (reason.encodeToByteArray().size > MAX_REASON_BYTES) reason = reason.dropLast(1)
        conn.close(CloseFrame.REFUSE, reason)
        onState(SyncConnectionState.Disconnected(message))
    }

    private fun send(conn: WebSocket, msg: SyncMessage) =
        conn.send(ProtocolJson.encodeToString(SyncMessage.serializer(), msg))

    /** To the tablet that is mirrored here. */
    fun sendToTablet(msg: SyncMessage) {
        mirrored?.takeIf { it.isOpen }?.let { send(it, msg) }
    }
}

private const val MAX_REASON_BYTES = 123

private fun computerName(): String =
    runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "2Sigma"

fun lanSyncUrls(): List<String> =
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .map { "ws://${it.hostAddress}:$DEFAULT_SYNC_PORT" }
        .toList()

fun qrMatrix(text: String): List<BooleanArray> {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    return List(m.height) { y -> BooleanArray(m.width) { x -> m[x, y] } }
}

/** Runs `adb reverse` for WS (:9876) and PDF HTTP (:9877) on the first attached device. */
fun runAdbReverse(): String {
    val serial = exec("adb", "devices").lines().drop(1)
        .map { it.split("\t") }.firstOrNull { it.size == 2 && it[1] == "device" }?.get(0)
        ?: return "No USB device attached (adb devices is empty)"
    exec("adb", "-s", serial, "reverse", "tcp:$DEFAULT_SYNC_PORT", "tcp:$DEFAULT_SYNC_PORT")
    exec("adb", "-s", serial, "reverse", "tcp:$DEFAULT_SOURCE_HTTP_PORT", "tcp:$DEFAULT_SOURCE_HTTP_PORT")
    return "adb reverse active for $serial: connect tablet to ws://127.0.0.1:$DEFAULT_SYNC_PORT"
}

private fun exec(vararg cmd: String): String {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "${cmd.joinToString(" ")} failed: $out" }
    return out
}
