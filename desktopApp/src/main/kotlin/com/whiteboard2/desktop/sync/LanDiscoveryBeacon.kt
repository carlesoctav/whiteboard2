package com.whiteboard2.desktop.sync

import com.whiteboard2.sync.DEFAULT_DISCOVERY_PORT
import com.whiteboard2.sync.DEFAULT_SYNC_PORT
import com.whiteboard2.sync.DISCOVERY_MAGIC
import com.whiteboard2.sync.DISCOVERY_PROBE
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

private const val SOCKET_TIMEOUT_MS = 1500
private const val BROADCAST_INTERVAL_NS = 1_500_000_000L

class LanDiscoveryBeacon(
    private val discoveryPort: Int = DEFAULT_DISCOVERY_PORT,
    private val syncPort: Int = DEFAULT_SYNC_PORT,
) {
    @Volatile
    private var running = false

    @Volatile
    private var socket: DatagramSocket? = null

    fun start() {
        running = true
        val sock = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = SOCKET_TIMEOUT_MS
            bind(InetSocketAddress("0.0.0.0", discoveryPort))
        }
        socket = sock

        val hostname = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("Whiteboard Desktop")
        val payload = "$DISCOVERY_MAGIC|$hostname|$syncPort".toByteArray(Charsets.UTF_8)

        thread(isDaemon = true, name = "lan-discovery-beacon") {
            val buf = ByteArray(256)
            var lastBroadcastNs = System.nanoTime() - BROADCAST_INTERVAL_NS
            while (running && !sock.isClosed) {
                val now = System.nanoTime()
                if (now - lastBroadcastNs >= BROADCAST_INTERVAL_NS) {
                    broadcastBeacon(sock, payload)
                    lastBroadcastNs = now
                }
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                    val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (msg == DISCOVERY_PROBE) {
                        sock.send(DatagramPacket(payload, payload.size, packet.address, packet.port))
                    }
                } catch (_: SocketTimeoutException) {
                    // Periodic tick; next iteration broadcasts beacon.
                } catch (_: SocketException) {
                    if (!running || sock.isClosed) break
                } catch (_: IOException) {
                    // Transient send/receive error on an interface; continue loop.
                }
            }
        }
    }

    fun stop() {
        running = false
        socket?.close()
        socket = null
    }

    private fun broadcastBeacon(sock: DatagramSocket, payload: ByteArray) {
        val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
        for (iface in NetworkInterface.getNetworkInterfaces().asSequence()) {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            for (ifaceAddr in iface.interfaceAddresses) {
                if (ifaceAddr.address is Inet4Address) {
                    ifaceAddr.broadcast?.let(targets::add)
                }
            }
        }
        for (target in targets) {
            try {
                sock.send(DatagramPacket(payload, payload.size, target, discoveryPort))
            } catch (_: IOException) {
                // Skip interfaces that reject broadcast (e.g. virtual/disconnected bridges).
            }
        }
    }
}
