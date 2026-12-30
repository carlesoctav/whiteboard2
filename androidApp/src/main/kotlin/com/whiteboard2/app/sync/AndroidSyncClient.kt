package com.whiteboard2.app.sync

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.DEFAULT_SOURCE_HTTP_PORT
import com.whiteboard2.sync.ProtocolJson
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPoint
import com.whiteboard2.sync.WHITEBOARD_PROTOCOL_VERSION
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val PING_INTERVAL_MS = 5_000L
private const val POINT_BATCH_MS = 8L
private const val MIN_BACKOFF_MS = 500L
private const val MAX_BACKOFF_MS = 8_000L
private const val KEY_LAST_URL = "last_ws_url"
private const val KEY_DEVICE_ID = "device_id"

private class PendingPointBatch(
    val docId: String,
    val pageIndex: Int,
    val strokeId: String,
    val points: MutableList<SyncPoint>,
)

/**
 * OkHttp WebSocket client for Whiteboard Sync Protocol v5.
 *
 * On every open it sends `Hello` followed by ONE binary frame holding the whole `whiteboard.db`
 * (from [dbBytesProvider]) so the desktop mirrors every notebook, note, item, page and stroke bit-for-bit.
 */
class AndroidSyncClient(
    private val prefs: SharedPreferences,
    private val deviceName: String,
    private val dbBytesProvider: () -> ByteArray,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    val deviceId: String = prefs.getString(KEY_DEVICE_ID, null)
        ?: UUID.randomUUID().toString().also { prefs.edit { putString(KEY_DEVICE_ID, it) } }

    private val _connectionState = MutableStateFlow<SyncConnectionState>(SyncConnectionState.Disconnected())
    val connectionState: StateFlow<SyncConnectionState> = _connectionState.asStateFlow()

    private val _inboundMessages = MutableSharedFlow<SyncMessage>(extraBufferCapacity = 256)
    val inboundMessages: SharedFlow<SyncMessage> = _inboundMessages.asSharedFlow()

    private val _connectedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val connectedEvents: SharedFlow<Unit> = _connectedEvents.asSharedFlow()

    private val lock = Any()
    private var activeSocket: WebSocket? = null
    private var handshakeComplete = false
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var flushPointsJob: Job? = null

    private var desiredUrl: String? = null
    private var autoReconnect = false
    private var pausedInBackground = false
    private var reconnectAttempt = 0
    private var pendingPoints: PendingPointBatch? = null

    fun savedUrl(): String = prefs.getString(KEY_LAST_URL, "")!!

    fun currentHttpBaseUrl(): String? {
        val raw = synchronized(lock) { desiredUrl } ?: savedUrl()
        if (raw.isBlank()) return null
        val host = URI(raw).host ?: return null
        return "http://$host:$DEFAULT_SOURCE_HTTP_PORT"
    }

    fun isConnected(): Boolean = _connectionState.value is SyncConnectionState.Connected

    fun connect(url: String) {
        val target = url.trim()
        require(target.startsWith("ws://") || target.startsWith("wss://")) {
            "WebSocket URL must start with ws:// or wss:// (got '$target')"
        }
        prefs.edit { putString(KEY_LAST_URL, target) }
        synchronized(lock) {
            desiredUrl = target
            autoReconnect = true
            pausedInBackground = false
            reconnectAttempt = 0
            openSocketLocked(target)
        }
    }

    fun disconnect() {
        synchronized(lock) {
            autoReconnect = false
            pausedInBackground = false
            desiredUrl = null
            reconnectAttempt = 0
            stopConnectionLocked()
            _connectionState.value = SyncConnectionState.Disconnected()
        }
    }

    fun pauseForBackground() {
        synchronized(lock) {
            if (!autoReconnect || pausedInBackground) return
            pausedInBackground = true
            stopConnectionLocked()
            _connectionState.value = SyncConnectionState.Disconnected()
        }
    }

    fun resumeFromBackground() {
        synchronized(lock) {
            if (!autoReconnect || !pausedInBackground) return
            pausedInBackground = false
            reconnectAttempt = 0
            openSocketLocked(desiredUrl!!)
        }
    }

    fun close() {
        disconnect()
        scope.cancel()
    }

    fun send(message: SyncMessage): Boolean {
        val socket = synchronized(lock) { if (handshakeComplete) activeSocket else null } ?: return false
        return socket.send(ProtocolJson.encodeToString(SyncMessage.serializer(), message))
    }

    suspend fun sendDatabaseSnapshot(): Boolean {
        if (!isConnected()) return false
        val bytes = withContext(Dispatchers.IO) { dbBytesProvider() }
        val socket = synchronized(lock) { if (handshakeComplete) activeSocket else null } ?: return false
        return socket.send(ByteString.of(*bytes))
    }

    fun sendStrokeBegin(
        docId: String,
        pageIndex: Int,
        strokeId: String,
        tool: WbTool,
        color: String,
        size: Float,
        point: WbPoint,
    ) {
        flushPendingPoints()
        send(
            SyncMessage.StrokeBegin(
                docId = docId,
                pageIndex = pageIndex,
                strokeId = strokeId,
                tool = tool,
                color = color,
                size = size,
                point = SyncPoint.fromWbPoint(point),
            ),
        )
    }

    fun queueStrokePoints(docId: String, pageIndex: Int, strokeId: String, points: List<WbPoint>) {
        val wire = points.map(SyncPoint::fromWbPoint)
        val toFlush: PendingPointBatch?
        synchronized(lock) {
            if (!handshakeComplete || activeSocket == null) return
            val existing = pendingPoints
            if (existing != null && existing.docId == docId && existing.pageIndex == pageIndex && existing.strokeId == strokeId) {
                existing.points.addAll(wire)
                toFlush = null
            } else {
                toFlush = existing
                pendingPoints = PendingPointBatch(docId, pageIndex, strokeId, wire.toMutableList())
            }
            if (flushPointsJob?.isActive != true) {
                flushPointsJob = scope.launch {
                    delay(POINT_BATCH_MS)
                    flushPendingPoints()
                }
            }
        }
        toFlush?.let(::sendBatch)
    }

    fun sendStrokeEnd(docId: String, pageIndex: Int, strokeId: String) {
        flushPendingPoints()
        send(SyncMessage.StrokeEnd(docId = docId, pageIndex = pageIndex, strokeId = strokeId))
    }

    fun flushPendingPoints() {
        val batch = synchronized(lock) {
            flushPointsJob?.cancel()
            flushPointsJob = null
            pendingPoints.also { pendingPoints = null }
        } ?: return
        sendBatch(batch)
    }

    private fun sendBatch(batch: PendingPointBatch) {
        send(
            SyncMessage.StrokePoints(
                docId = batch.docId,
                pageIndex = batch.pageIndex,
                strokeId = batch.strokeId,
                points = batch.points,
            ),
        )
    }

    private fun openSocketLocked(url: String) {
        stopConnectionLocked()
        _connectionState.value = SyncConnectionState.Connecting(url)

        lateinit var socketRef: WebSocket
        socketRef = okHttpClient.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val current = synchronized(lock) { activeSocket === socketRef }
                    if (!current) return
                    webSocket.send(
                        ProtocolJson.encodeToString(
                            SyncMessage.serializer(),
                            SyncMessage.Hello(
                                deviceId = deviceId,
                                deviceName = deviceName,
                                protocolVersion = WHITEBOARD_PROTOCOL_VERSION,
                            ),
                        ),
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val current = synchronized(lock) { activeSocket === socketRef }
                    if (!current) return
                    val message = try {
                        ProtocolJson.decodeFromString(SyncMessage.serializer(), text)
                    } catch (e: SerializationException) {
                        Log.w("AndroidSyncClient", "The desktop runs another version", e)
                        return
                    }
                    handleInbound(socketRef, url, message)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    handleClose(socketRef, code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleClose(socketRef, code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    handleDisconnect(socketRef, t.message ?: t.javaClass.simpleName)
                }
            },
        )
        activeSocket = socketRef
    }

    private fun startPingLoopLocked(webSocket: WebSocket) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(PING_INTERVAL_MS)
                if (synchronized(lock) { activeSocket !== webSocket }) break
                webSocket.send(
                    ProtocolJson.encodeToString(SyncMessage.serializer(), SyncMessage.Ping(System.currentTimeMillis())),
                )
            }
        }
    }

    private fun stopConnectionLocked() {
        reconnectJob?.cancel()
        reconnectJob = null
        pingJob?.cancel()
        pingJob = null
        flushPointsJob?.cancel()
        flushPointsJob = null
        pendingPoints = null
        handshakeComplete = false
        val old = activeSocket
        activeSocket = null
        old?.close(1000, "client_disconnect")
    }

    private fun handleClose(socket: WebSocket, code: Int, reason: String) {
        val error = when {
            code == 1000 -> reason.takeIf { it.isNotBlank() && it != "client_disconnect" }
            reason.isNotBlank() -> reason
            else -> "Disconnected (code $code)"
        }
        val refused = code == 1003 || code == 1008
        handleDisconnect(socket, error, stopReconnect = refused)
    }

    private fun handleDisconnect(socket: WebSocket, error: String?, stopReconnect: Boolean = false) {
        synchronized(lock) {
            if (activeSocket !== socket) return
            pingJob?.cancel()
            pingJob = null
            flushPointsJob?.cancel()
            flushPointsJob = null
            pendingPoints = null
            handshakeComplete = false
            activeSocket = null
            if (stopReconnect) autoReconnect = false
            _connectionState.value = SyncConnectionState.Disconnected(error)

            val url = desiredUrl
            if (autoReconnect && !pausedInBackground && url != null) {
                val backoff = (MIN_BACKOFF_MS shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(MAX_BACKOFF_MS)
                reconnectAttempt += 1
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    delay(backoff)
                    synchronized(lock) {
                        if (autoReconnect && !pausedInBackground && activeSocket == null && desiredUrl == url) {
                            openSocketLocked(url)
                        }
                    }
                }
            }
        }
    }

    private fun handleInbound(socket: WebSocket, url: String, message: SyncMessage) {
        when (message) {
            is SyncMessage.Hello -> handleHello(socket, url, message)
            is SyncMessage.Pong -> {
                val state = _connectionState.value as? SyncConnectionState.Connected ?: return
                val rtt = (System.currentTimeMillis() - message.ts).coerceAtLeast(0L)
                _connectionState.value = state.copy(latencyMs = rtt)
            }
            is SyncMessage.Ping -> {
                if (synchronized(lock) { activeSocket === socket && handshakeComplete }) {
                    send(SyncMessage.Pong(ts = message.ts))
                }
            }
            else -> {
                if (synchronized(lock) { activeSocket === socket && handshakeComplete }) {
                    _inboundMessages.tryEmit(message)
                }
            }
        }
    }

    private fun handleHello(socket: WebSocket, url: String, hello: SyncMessage.Hello) {
        val alreadyHandshaked = synchronized(lock) {
            if (activeSocket !== socket) return
            handshakeComplete
        }
        if (alreadyHandshaked) {
            val state = _connectionState.value as? SyncConnectionState.Connected ?: return
            _connectionState.value = state.copy(peerName = hello.deviceName)
            return
        }

        val peerLabel = hello.deviceName.ifBlank { "The desktop" }
        when {
            hello.protocolVersion < WHITEBOARD_PROTOCOL_VERSION -> {
                val msg = "\"$peerLabel\" has an older version of the app. Update it to 2Sigma, then connect again."
                refuseSocket(socket, msg)
                return
            }
            hello.protocolVersion > WHITEBOARD_PROTOCOL_VERSION -> {
                val msg = "\"$peerLabel\" has a newer version of 2Sigma. Update 2Sigma on this tablet."
                refuseSocket(socket, msg)
                return
            }
        }

        val dbBytes = try {
            dbBytesProvider()
        } catch (e: Exception) {
            Log.e("AndroidSyncClient", "Couldn't read notes for desktop sync", e)
            refuseSocket(socket, e.message ?: "Couldn't read notes")
            return
        }

        val ready = synchronized(lock) {
            if (activeSocket !== socket) return
            socket.send(ByteString.of(*dbBytes))
            handshakeComplete = true
            reconnectAttempt = 0
            _connectionState.value = SyncConnectionState.Connected(url = url, peerName = hello.deviceName)
            startPingLoopLocked(socket)
            true
        }
        if (ready) _connectedEvents.tryEmit(Unit)
    }

    private fun refuseSocket(socket: WebSocket, message: String) {
        synchronized(lock) {
            if (activeSocket !== socket) return
            autoReconnect = false
            handshakeComplete = false
            pingJob?.cancel()
            pingJob = null
            flushPointsJob?.cancel()
            flushPointsJob = null
            pendingPoints = null
            activeSocket = null
            _connectionState.value = SyncConnectionState.Disconnected(message)
        }
        var reason = message
        while (reason.encodeToByteArray().size > MAX_CLOSE_REASON_BYTES) reason = reason.dropLast(1)
        socket.close(1003, reason)
    }

    private companion object {
        const val MAX_CLOSE_REASON_BYTES = 123
    }
}
