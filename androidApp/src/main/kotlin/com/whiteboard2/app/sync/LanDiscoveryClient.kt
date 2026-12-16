package com.whiteboard2.app.sync

import android.content.Context
import android.net.wifi.WifiManager
import com.whiteboard2.sync.DEFAULT_DISCOVERY_PORT
import com.whiteboard2.sync.DISCOVERY_MAGIC
import com.whiteboard2.sync.DISCOVERY_PROBE
import com.whiteboard2.sync.DiscoveredHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

private const val SOCKET_TIMEOUT_MS = 1_500
private const val PROBE_INTERVAL_MS = 2_000L
private const val STALE_HOST_MS = 6_000L
private const val MAX_PACKET_BYTES = 512

/**
 * Zero-ADB UDP LAN auto-discovery client.
 *
 * Broadcasts [DISCOVERY_PROBE] to `255.255.255.255` and all active IPv4 subnet broadcast
 * addresses every 2s, listens for `"$DISCOVERY_MAGIC|<name>|<port>"` beacons/replies,
 * and exposes live [discoveredHosts] (pruning hosts unseen for >6s).
 */
class LanDiscoveryClient(context: Context) {

    private val appContext = context.applicationContext
    private val probeBytes = DISCOVERY_PROBE.toByteArray(Charsets.UTF_8)

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = _discoveredHosts.asStateFlow()

    private val lock = Any()
    @Volatile
    private var running = false
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var workerThread: Thread? = null

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            _discoveredHosts.value = emptyList()

            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mLock = wifi?.createMulticastLock("wb2_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = mLock

            workerThread = Thread({ scanLoop(mLock) }, "wb2-lan-discovery").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            socket?.close()
            socket = null
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
            workerThread = null
            _discoveredHosts.value = emptyList()
        }
    }

    private fun scanLoop(mLock: WifiManager.MulticastLock?) {
        val seen = LinkedHashMap<String, Pair<DiscoveredHost, Long>>()
        val buffer = ByteArray(MAX_PACKET_BYTES)
        var lastProbeMs = 0L
        var sock: DatagramSocket? = null

        try {
            val created = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
                try {
                    bind(InetSocketAddress(DEFAULT_DISCOVERY_PORT))
                } catch (_: BindException) {
                    bind(InetSocketAddress(0))
                }
            }
            synchronized(lock) {
                if (!running || multicastLock !== mLock) {
                    created.close()
                    return
                }
                socket = created
                sock = created
            }

            while (running && !created.isClosed) {
                val now = System.currentTimeMillis()
                if (now - lastProbeMs >= PROBE_INTERVAL_MS) {
                    sendProbes(created)
                    lastProbeMs = now
                }

                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    created.receive(packet)
                    parseBeacon(packet)?.let { host ->
                        seen[host.url] = host to System.currentTimeMillis()
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal tick: prune stale hosts and send next probe.
                } catch (_: IOException) {
                    if (!running || created.isClosed) break
                }

                val cutoff = System.currentTimeMillis() - STALE_HOST_MS
                seen.entries.removeAll { it.value.second < cutoff }
                val live = seen.values
                    .map { it.first }
                    .sortedWith(compareBy<DiscoveredHost> { it.name.lowercase() }.thenBy { it.url })
                if (_discoveredHosts.value != live) {
                    _discoveredHosts.value = live
                }
            }
        } finally {
            synchronized(lock) {
                if (sock != null && socket === sock) {
                    sock!!.close()
                    socket = null
                    running = false
                }
                if (multicastLock === mLock) {
                    mLock?.let { if (it.isHeld) it.release() }
                    multicastLock = null
                }
            }
        }
    }

    private fun sendProbes(sock: DatagramSocket) {
        for (target in broadcastTargets()) {
            if (!running || sock.isClosed) return
            try {
                sock.send(DatagramPacket(probeBytes, probeBytes.size, target, DEFAULT_DISCOVERY_PORT))
            } catch (_: IOException) {
                // Skip interfaces that reject broadcast; continue to Wi-Fi target.
            }
        }
    }

    private fun broadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        targets += InetAddress.getByName("255.255.255.255")
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return targets.toList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.interfaceAddresses) {
                val bcast = addr.broadcast ?: continue
                if (bcast is Inet4Address) targets += bcast
            }
        }
        return targets.toList()
    }

    private fun parseBeacon(packet: DatagramPacket): DiscoveredHost? {
        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
        val parts = text.split('|', limit = 3)
        if (parts.size != 3 || parts[0] != DISCOVERY_MAGIC) return null
        val name = parts[1].trim()
        val port = parts[2].trim().toIntOrNull() ?: return null
        if (name.isEmpty() || port !in 1..65535) return null
        val hostAddress = packet.address.hostAddress ?: return null
        return DiscoveredHost(name = name, url = "ws://$hostAddress:$port")
    }
}
