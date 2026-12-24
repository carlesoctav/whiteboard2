package com.whiteboard2.desktop.sync

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.whiteboard2.sync.DEFAULT_SOURCE_HTTP_PORT
import com.whiteboard2.sync.DEFAULT_SYNC_PORT
import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer

private class Peer(val deviceId: String, val deviceName: String)

class DesktopSyncServer(
    private val onDatabase: (deviceId: String, deviceName: String, dbBytes: ByteArray) -> Unit,
    private val onSyncMessage: (SyncMessage) -> Unit,
    private val onState: (SyncConnectionState) -> Unit,
) : WebSocketServer(InetSocketAddress("0.0.0.0", DEFAULT_SYNC_PORT)) {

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
        if (connections.isEmpty()) onState(SyncConnectionState.Disconnected())
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        onState(SyncConnectionState.Disconnected(ex.message))
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val peer = conn.getAttachment<Peer>()
        val bytes = ByteArray(message.remaining()).also { message.get(it) }
        onDatabase(peer.deviceId, peer.deviceName, bytes)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        when (val msg = ProtocolJson.decodeFromString(SyncMessage.serializer(), message)) {
            is SyncMessage.Hello -> {
                conn.setAttachment(Peer(msg.deviceId.ifBlank { msg.deviceName }, msg.deviceName))
                send(conn, SyncMessage.Hello(deviceName = "Whiteboard Desktop"))
                onState(SyncConnectionState.Connected(conn.remoteSocketAddress.toString(), msg.deviceName))
            }
            is SyncMessage.Ping -> send(conn, SyncMessage.Pong(msg.ts))
            else -> onSyncMessage(msg)
        }
    }

    private fun send(conn: WebSocket, msg: SyncMessage) =
        conn.send(ProtocolJson.encodeToString(SyncMessage.serializer(), msg))

    fun broadcast(msg: SyncMessage) =
        broadcast(ProtocolJson.encodeToString(SyncMessage.serializer(), msg))
}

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
