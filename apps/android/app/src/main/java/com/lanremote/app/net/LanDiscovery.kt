package com.lanremote.app.net

import com.lanremote.app.proto.DiscoveryBeacon
import com.lanremote.app.proto.RcProtoConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredPeer(
    val beacon: DiscoveryBeacon,
    val ip: String,
    val lastSeenMs: Long
)

object LanUtils {
    fun getLocalIpv4Address(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            var fallback: String? = null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    fun broadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        ia.broadcast?.let { result.add(it) }
                    }
                }
            }
        }
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        return result.toList()
    }
}

/**
 * Periodically broadcasts this device's DiscoveryBeacon over UDP port 29876.
 */
class DiscoveryAdvertiser(
    private val beacon: DiscoveryBeacon,
    private val targetHost: String? = null,
    private val targetPort: Int = RcProtoConstants.DEFAULT_DISCOVERY_PORT,
    private val intervalMs: Long = 2_000L
) : Closeable {
    private val running = AtomicBoolean(true)
    private var socket: DatagramSocket? = null
    private val thread = Thread({ runLoop() }, "rc-discovery-adv").apply {
        isDaemon = true
        start()
    }

    private fun runLoop() {
        val payload = beacon.encode()
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(0))
            }
        } catch (_: Exception) {
            return
        }
        socket = sock
        try {
            while (running.get()) {
                val targets = if (targetHost != null) {
                    listOf(InetAddress.getByName(targetHost))
                } else {
                    LanUtils.broadcastAddresses()
                }
                for (addr in targets) {
                    runCatching {
                        val pkt = DatagramPacket(payload, payload.size, addr, targetPort)
                        sock.send(pkt)
                    }
                }
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } finally {
            runCatching { sock.close() }
        }
    }

    override fun close() {
        if (running.compareAndSet(false, false) || running.getAndSet(false)) {
            thread.interrupt()
            runCatching { socket?.close() }
        }
    }
}

/**
 * Listens on UDP port 29876 (or custom port for tests) for LAN peers and exposes StateFlow<List<DiscoveredPeer>>.
 */
class DiscoveryScanner(
    private val listenPort: Int = RcProtoConstants.DEFAULT_DISCOVERY_PORT,
    private val localDeviceId: String? = null,
    private val ttlMs: Long = 10_000L
) : Closeable {
    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val peerMap = ConcurrentHashMap<String, DiscoveredPeer>()
    private val running = AtomicBoolean(true)
    @Volatile
    private var socket: DatagramSocket? = null
    @Volatile
    var boundPort: Int = listenPort
        private set

    private val thread = Thread({ runLoop() }, "rc-discovery-scan").apply {
        isDaemon = true
        start()
    }

    fun startAndWaitBound(timeoutMs: Long = 1000L): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (socket == null && running.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        return boundPort
    }

    private fun runLoop() {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
                bind(InetSocketAddress(listenPort))
            }
        } catch (_: Exception) {
            return
        }
        boundPort = sock.localPort
        socket = sock
        val buf = ByteArray(4096)
        try {
            while (running.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val data = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                    val beacon = runCatching { DiscoveryBeacon.decode(data) }.getOrNull()
                    if (beacon != null && beacon.deviceId != localDeviceId) {
                        val ip = pkt.address?.hostAddress ?: continue
                        peerMap[beacon.deviceId] = DiscoveredPeer(
                            beacon = beacon,
                            ip = ip,
                            lastSeenMs = System.currentTimeMillis()
                        )
                        publishPeers()
                    }
                } catch (_: SocketTimeoutException) {
                    pruneExpired()
                } catch (_: Exception) {
                    if (!running.get()) break
                    pruneExpired()
                }
            }
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun pruneExpired() {
        val cutoff = System.currentTimeMillis() - ttlMs
        var changed = false
        val it = peerMap.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.lastSeenMs < cutoff) {
                it.remove()
                changed = true
            }
        }
        if (changed) publishPeers()
    }

    private fun publishPeers() {
        _peers.value = peerMap.values.sortedBy { it.beacon.deviceName.lowercase() }
    }

    override fun close() {
        if (running.getAndSet(false)) {
            thread.interrupt()
            runCatching { socket?.close() }
        }
    }
}
