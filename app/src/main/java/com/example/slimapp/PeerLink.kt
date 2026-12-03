package com.example.slimapp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class PeerDevice(
    val deviceId: String,
    val label: String,
    val hostAddress: String,
    val lastSeenMs: Long
)

/**
 * App 之间的局域网链路：UDP 广播发现设备，TCP 传语音。
 * （单个 UDP 包最大约 64KB，较长的语音必须走 TCP。）
 */
class PeerLink(
    private val selfId: () -> String,
    private val selfLabel: () -> String,
    private val isBlocked: (String) -> Boolean,
    private val onPeersChanged: () -> Unit,
    private val onAudio: (WalkieTalkieProtocol.Packet.Audio) -> Unit,
    private val linkPort: Int = WalkieTalkieProtocol.PORT
) {
    private val peers = ConcurrentHashMap<String, PeerDevice>()
    private val pool = Executors.newCachedThreadPool()
    private var timer: ScheduledExecutorService? = null

    @Volatile
    private var running = false
    private var udp: DatagramSocket? = null
    private var tcp: ServerSocket? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true
        udp = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1500
                bind(InetSocketAddress(linkPort))
            }
        }.getOrNull()
        tcp = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(linkPort))
            }
        }.getOrNull()
        udp?.let { s -> pool.execute { udpLoop(s) } }
        tcp?.let { s -> pool.execute { tcpLoop(s) } }
        timer = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ runCatching { tick() } }, 0L, 4L, TimeUnit.SECONDS)
        }
    }

    /** 端口被占用（例如旧的对讲机 App 还在运行）时为 false */
    val isListening: Boolean get() = udp != null && tcp != null

    @Synchronized
    fun stop() {
        running = false
        timer?.shutdownNow()
        runCatching { udp?.close() }
        runCatching { tcp?.close() }
        udp = null
        tcp = null
        peers.clear()
        pool.shutdownNow()
    }

    fun activePeers(): List<PeerDevice> =
        peers.values.filter { !isBlocked(it.deviceId) }.sortedBy { it.label.lowercase() }

    fun forget(deviceId: String) {
        peers.remove(deviceId)
        onPeersChanged()
    }

    fun announce() {
        if (running) runCatching { pool.execute { broadcastPing() } }
    }

    /** targetId 为空表示发给全部在线设备。返回 (成功数, 目标数)。会阻塞，请在后台线程调用。 */
    fun sendAudio(targetId: String, senderLabel: String, audio: ByteArray): Pair<Int, Int> {
        val targets = activePeers().filter { targetId.isEmpty() || it.deviceId == targetId }
        if (targets.isEmpty()) return 0 to 0
        val payload = WalkieTalkieProtocol.encodeAudio(selfId(), senderLabel, targetId, audio)
        val results = targets.map { peer ->
            pool.submit<Boolean> { sendTcp(peer.hostAddress, payload) || sendUdp(peer.hostAddress, payload) }
        }
        val ok = results.count { runCatching { it.get(20L, TimeUnit.SECONDS) }.getOrDefault(false) }
        return ok to targets.size
    }

    private fun sendTcp(host: String, payload: ByteArray): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, linkPort), 3000)
            s.getOutputStream().apply {
                write(payload)
                flush()
            }
        }
    }.isSuccess

    /** 兼容旧版对讲机 App（只收 UDP），仅适用于短语音 */
    private fun sendUdp(host: String, payload: ByteArray): Boolean {
        if (payload.size > 60_000) return false
        return runCatching {
            DatagramSocket().use { it.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), linkPort)) }
        }.isSuccess
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val expired = peers.filterValues { now - it.lastSeenMs > 25_000L }.keys
        if (expired.isNotEmpty()) {
            expired.forEach { peers.remove(it) }
            onPeersChanged()
        }
        broadcastPing()
    }

    private fun broadcastPing() {
        val payload = WalkieTalkieProtocol.encodePing(selfId(), selfLabel())
        val targets = linkedSetOf<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            for (intf in NetworkInterface.getNetworkInterfaces()) {
                if (!intf.isUp || intf.isLoopback) continue
                intf.interfaceAddresses.forEach { a -> a.broadcast?.let { targets.add(it) } }
            }
        }
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                targets.forEach { addr ->
                    runCatching { s.send(DatagramPacket(payload, payload.size, addr, linkPort)) }
                }
            }
        }
    }

    private fun udpLoop(socket: DatagramSocket) {
        val buf = ByteArray(65_536)
        while (running && !socket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (!running) break
                continue
            }
            val host = packet.address?.hostAddress ?: continue
            runCatching {
                WalkieTalkieProtocol.decode(packet.data, packet.length)?.let { handle(it, host) }
            }
        }
    }

    private fun tcpLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                if (!running) break
                continue
            }
            runCatching {
                pool.execute {
                    runCatching {
                        socket.use { s ->
                            s.soTimeout = 15_000
                            val input = BufferedInputStream(s.getInputStream())
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(16_384)
                            while (out.size() <= WalkieTalkieProtocol.MAX_PACKET_BYTES) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                            val raw = out.toByteArray()
                            val host = s.inetAddress?.hostAddress
                            val packet = WalkieTalkieProtocol.decode(raw, raw.size)
                            if (host != null && packet is WalkieTalkieProtocol.Packet.Audio) handle(packet, host)
                        }
                    }
                }
            }
        }
    }

    private fun handle(packet: WalkieTalkieProtocol.Packet, host: String) {
        when (packet) {
            is WalkieTalkieProtocol.Packet.Ping -> {
                if (packet.senderId == selfId() || isBlocked(packet.senderId)) return
                val old = peers.put(
                    packet.senderId,
                    PeerDevice(packet.senderId, packet.senderLabel.ifBlank { host }, host, System.currentTimeMillis())
                )
                if (old == null || old.label != packet.senderLabel || old.hostAddress != host) onPeersChanged()
            }
            is WalkieTalkieProtocol.Packet.Audio -> {
                if (packet.senderId == selfId() || isBlocked(packet.senderId)) return
                if (packet.targetId.isEmpty() || packet.targetId == selfId()) onAudio(packet)
            }
        }
    }
}
