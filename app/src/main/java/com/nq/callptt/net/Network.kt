package com.nq.callptt.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume

private const val TAG = "NQNet"

object NetUtils {
    fun localIpv4(): String? = try {
        val candidates = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress }
                    .map { ni.name to (it.hostAddress ?: "") }
            }
        (candidates.firstOrNull { it.first.startsWith("wlan") }
            ?: candidates.firstOrNull { it.first.startsWith("swlan") || it.first.startsWith("ap") }
            ?: candidates.firstOrNull { !it.first.startsWith("rmnet") }
            ?: candidates.firstOrNull())?.second
    } catch (e: Exception) {
        null
    }

    fun broadcastAddresses(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .forEach { ni -> ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { out.add(it) } } }
        } catch (_: Exception) {
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return out.toList()
    }

    private val ipv4 = Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
    fun isValidIpv4(s: String): Boolean = ipv4.matches(s.trim())
}

/**
 * Tracks presence of every NQ device: seen directly on the LAN, or listed by the NQ Call server.
 * When the same employee is reachable both ways the LAN route wins (lower latency, no server load).
 */
class PeerRegistry {
    private val lan = ConcurrentHashMap<String, Peer>()
    private val server = ConcurrentHashMap<String, Peer>()
    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    /** Employee codes that belong to this device (never listed as peers). */
    @Volatile var myCodes: Set<String> = emptySet()
        set(value) { field = value.filter { it.isNotBlank() }.map { it.lowercase() }.toSet(); publish() }

    fun get(id: String): Peer? = lan[id] ?: server[id]

    fun upsert(m: ControlMessage, ip: String) {
        val old = lan[m.from]
        lan[m.from] = Peer(
            deviceId = m.from,
            name = m.name.ifBlank { old?.name ?: "?" },
            code = m.code.ifBlank { old?.code ?: "" },
            department = m.dept.ifBlank { old?.department ?: "" },
            deviceName = m.device.ifBlank { old?.deviceName ?: "" },
            ip = ip,
            lastSeen = System.currentTimeMillis(),
            online = true,
            via = Via.LAN
        )
        publish()
    }

    fun setServerPeers(list: List<Peer>) {
        val now = System.currentTimeMillis()
        val fresh = list.associateBy { it.deviceId }
        server.keys.retainAll(fresh.keys)
        fresh.forEach { (id, p) ->
            val old = server[id]
            server[id] = if (p.online) p.copy(lastSeen = now) else p.copy(lastSeen = old?.lastSeen ?: 0L)
        }
        publish()
    }

    fun clearServer() {
        server.clear(); publish()
    }

    fun markOffline(id: String) {
        lan[id]?.let { lan[id] = it.copy(online = false) }
        publish()
    }

    fun markAllOffline() {
        lan.forEach { (k, v) -> lan[k] = v.copy(online = false) }
        publish()
    }

    fun sweep(timeoutMs: Long) {
        val now = System.currentTimeMillis()
        var changed = false
        lan.forEach { (k, v) ->
            if (v.online && now - v.lastSeen > timeoutMs) {
                lan[k] = v.copy(online = false); changed = true
            }
        }
        if (changed) publish()
    }

    private fun publish() {
        val mine = myCodes
        val lanList = lan.values.filter { it.code.lowercase() !in mine }
        val lanOnlineCodes = lanList.filter { it.online }.map { it.code.lowercase() }.toSet()
        val srvList = server.values.filter { val c = it.code.lowercase(); c !in mine && c !in lanOnlineCodes }
        val srvOnlineCodes = srvList.filter { it.online }.map { it.code.lowercase() }.toSet()
        val srvCodes = srvList.map { it.code.lowercase() }.toSet()
        // Hide stale offline LAN entries for employees the server already lists.
        val lanShown = lanList.filter { it.online || (it.code.lowercase() !in srvOnlineCodes && it.code.lowercase() !in srvCodes) }
        _peers.value = (lanShown + srvList)
            .sortedWith(compareByDescending<Peer> { it.online }.thenBy { it.name })
    }
}

/** UDP socket for presence beacons + call/PTT signaling. */
class ControlChannel(private val scope: CoroutineScope) {
    data class Received(val msg: ControlMessage, val address: InetAddress)

    private val sendDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    @Volatile private var socket: DatagramSocket? = null
    private var rxJob: Job? = null
    private val _incoming = MutableSharedFlow<Received>(extraBufferCapacity = 256)
    val incoming: SharedFlow<Received> = _incoming

    fun open() {
        close()
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            bind(InetSocketAddress(Ports.CONTROL))
        }
        socket = s
        rxJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(8192)
            while (isActive && !s.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    s.receive(pkt)
                    ControlMessage.decode(pkt.data, pkt.length)?.let { _incoming.tryEmit(Received(it, pkt.address)) }
                } catch (e: SocketException) {
                    if (s.isClosed) break
                } catch (e: Exception) {
                    Log.w(TAG, "control rx", e)
                }
            }
        }
    }

    fun close() {
        rxJob?.cancel(); rxJob = null
        socket?.close(); socket = null
    }

    fun send(msg: ControlMessage, to: InetAddress) {
        val data = msg.encode()
        scope.launch(sendDispatcher) { sendRaw(data, to) }
    }

    fun send(msg: ControlMessage, ip: String) {
        val data = msg.encode()
        scope.launch(sendDispatcher) {
            try { sendRaw(data, InetAddress.getByName(ip)) } catch (_: Exception) {}
        }
    }

    fun broadcast(msg: ControlMessage) {
        val data = msg.encode()
        scope.launch(sendDispatcher) { NetUtils.broadcastAddresses().forEach { sendRaw(data, it) } }
    }

    private fun sendRaw(data: ByteArray, to: InetAddress) {
        val s = socket ?: return
        try {
            s.send(DatagramPacket(data, data.size, to, Ports.CONTROL))
        } catch (e: Exception) {
            Log.v(TAG, "send to $to failed: ${e.message}")
        }
    }
}

/** Android NSD (mDNS/DNS-SD) registration + discovery. Found hosts get a HELLO. */
class NsdDiscovery(
    context: Context,
    private val scope: CoroutineScope,
    private val onHostFound: (InetAddress) -> Unit
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    private var worker: Job? = null

    fun start(serviceName: String, attrs: Map<String, String>) {
        stop()
        val queue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            serviceType = NSD_SERVICE_TYPE
            port = Ports.CONTROL
            attrs.forEach { (k, v) -> setAttribute(k, v.take(60)) }
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) { Log.i(TAG, "NSD registered ${si.serviceName}") }
            override fun onRegistrationFailed(si: NsdServiceInfo, err: Int) { Log.w(TAG, "NSD reg failed $err") }
            override fun onServiceUnregistered(si: NsdServiceInfo) {}
            override fun onUnregistrationFailed(si: NsdServiceInfo, err: Int) {}
        }
        val disc = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, err: Int) { Log.w(TAG, "NSD discovery failed $err") }
            override fun onStopDiscoveryFailed(type: String, err: Int) {}
            override fun onServiceFound(si: NsdServiceInfo) {
                if (si.serviceType.contains("nqptt")) queue.trySend(si)
            }
            override fun onServiceLost(si: NsdServiceInfo) {}
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg); regListener = reg
        } catch (e: Exception) { Log.w(TAG, "NSD register", e) }
        try {
            nsd.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, disc); discListener = disc
        } catch (e: Exception) { Log.w(TAG, "NSD discover", e) }

        worker = scope.launch {
            for (si in queue) {
                resolve(si)?.let(onHostFound)
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(si: NsdServiceInfo): InetAddress? = withTimeoutOrNull(5000) {
        suspendCancellableCoroutine { cont ->
            try {
                nsd.resolveService(si, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, err: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(s.host)
                    }
                })
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    fun stop() {
        worker?.cancel(); worker = null
        regListener?.let { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        discListener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        regListener = null; discListener = null
    }
}
