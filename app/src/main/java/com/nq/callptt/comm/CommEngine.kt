package com.nq.callptt.comm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.nq.callptt.audio.AudioPacket
import com.nq.callptt.audio.AudioRouter
import com.nq.callptt.audio.AudioTransport
import com.nq.callptt.audio.Tones
import com.nq.callptt.data.AppDatabase
import com.nq.callptt.data.CallDirection
import com.nq.callptt.data.CallLogEntity
import com.nq.callptt.data.ManualPeerEntity
import com.nq.callptt.data.ProfileEntity
import com.nq.callptt.data.ProfileRepository
import com.nq.callptt.data.ServerConfigEntity
import com.nq.callptt.net.ControlChannel
import com.nq.callptt.net.ControlMessage
import com.nq.callptt.net.MsgType
import com.nq.callptt.net.NetUtils
import com.nq.callptt.net.NsdDiscovery
import com.nq.callptt.net.Peer
import com.nq.callptt.net.PeerRegistry
import com.nq.callptt.net.Via
import com.nq.callptt.service.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress

data class ConnectionState(
    val running: Boolean = false,
    val wifi: Boolean = false,
    val ip: String? = null
)

/**
 * Owns every network/audio resource. Lives in the process (AppGraph) and is driven by CommService.
 */
class CommEngine(
    val context: Context,
    private val profileRepo: ProfileRepository,
    private val db: AppDatabase
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val peers = PeerRegistry()
    val audio = AudioTransport()
    val tones = Tones(context)
    val router = AudioRouter(context)
    private val control = ControlChannel(scope)

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events

    private val _connection = MutableStateFlow(ConnectionState())
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    @Volatile var profile: ProfileEntity? = null
        private set

    val calls = CallController(this)
    val ptt = PttController(this)
    val selfTest = SelfTest(this)
    val voicemail = VoicemailManager(this)
    val server = ServerLink(this)
    val serverConfig: Flow<ServerConfigEntity?> = db.serverConfigDao().observe()

    private val mutex = Mutex()
    private val jobs = mutableListOf<Job>()
    private var nsd: NsdDiscovery? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    init {
        scope.launch {
            profileRepo.profile.collect {
                profile = it
                peers.myCodes = setOfNotNull(it?.code, server.myCode)
            }
        }
        audio.onPacket = { p, _ -> onAudioPacket(p) }
        scope.launch { control.incoming.collect { handle(it) } }
    }

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        scope.launch {
            mutex.withLock {
                if (_connection.value.running) return@withLock
                val p = profileRepo.get() ?: return@withLock
                profile = p
                try {
                    control.open()
                    audio.open()
                } catch (e: Exception) {
                    Log.e(TAG, "socket open failed", e)
                    toast("تعذر فتح منافذ الشبكة: ${e.message}")
                    control.close(); audio.close()
                    return@withLock
                }
                acquireLocks()
                registerNetworkCallback()
                startNsd(p)
                jobs += scope.launch { beaconLoop() }
                jobs += scope.launch { while (isActive) { delay(2000); peers.sweep(PEER_TIMEOUT_MS) } }
                _connection.update { it.copy(running = true, ip = NetUtils.localIpv4(), wifi = isOnWifi()) }
                control.broadcast(baseMsg(MsgType.HELLO, reply = true))
                server.start(db.serverConfigDao().get() ?: defaultServerConfig(p).also { db.serverConfigDao().upsert(it) })
            }
        }
    }

    fun stop() {
        scope.launch {
            mutex.withLock {
                if (!_connection.value.running) return@withLock
                calls.hangup()
                ptt.stopAll()
                control.broadcast(baseMsg(MsgType.BYE))
                delay(250)
                server.stop()
                jobs.forEach { it.cancel() }; jobs.clear()
                nsd?.stop(); nsd = null
                unregisterNetworkCallback()
                releaseLocks()
                control.close()
                audio.close()
                peers.markAllOffline()
                _connection.update { it.copy(running = false) }
            }
        }
    }

    /** Re-announce + restart discovery (after profile edit or manual refresh). */
    fun refresh() {
        scope.launch {
            if (!_connection.value.running) return@launch
            profileRepo.get()?.let { profile = it; startNsd(it) }
            control.broadcast(baseMsg(MsgType.HELLO, reply = true))
            _connection.update { it.copy(ip = NetUtils.localIpv4(), wifi = isOnWifi()) }
        }
    }

    // ---------------------------------------------------------------- messaging

    fun baseMsg(
        type: String,
        callId: String? = null,
        channel: String? = null,
        text: String? = null,
        reply: Boolean = false
    ): ControlMessage {
        val p = profile
        return ControlMessage(
            type = type, from = p?.deviceId ?: "", name = p?.name ?: "", code = p?.code ?: "",
            dept = p?.department ?: "", device = p?.deviceName ?: "",
            callId = callId, channel = channel, text = text, reply = reply
        )
    }

    /** Sends a signaling message to a peer over whichever route reaches it (LAN or server). */
    fun sendTo(peer: Peer, type: String, callId: String? = null, channel: String? = null, text: String? = null) {
        val msg = baseMsg(type, callId, channel, text)
        if (peer.via == Via.SERVER) server.relay(peer.code, msg) else control.send(msg, peer.ip)
    }

    /** Builds a sender that fans one audio packet out to every target on its own route. */
    fun audioSink(targets: List<Peer>): (ByteArray) -> Unit {
        val lanAddrs = targets.filter { it.via == Via.LAN }.mapNotNull {
            try { InetAddress.getByName(it.ip) } catch (_: Exception) { null }
        }
        val relayNos = targets.filter { it.via == Via.SERVER && it.relayNo > 0 }.map { it.relayNo }.toIntArray()
        return { pkt ->
            lanAddrs.forEach { audio.send(pkt, it) }
            if (relayNos.isNotEmpty()) server.sendAudio(relayNos, pkt)
        }
    }

    fun onAudioPacket(p: AudioPacket.Parsed) {
        calls.onAudio(p)
        ptt.onAudio(p)
        voicemail.onAudio(p)
    }

    fun sendAlert(peer: Peer, text: String) {
        if (!peer.online) { toast("${peer.name} غير متصل"); return }
        repeat(2) { sendTo(peer, MsgType.NOTIFY, text = text) }
        toast("تم إرسال التنبيه إلى ${peer.name}")
    }

    private fun handle(r: ControlChannel.Received) {
        val m = r.msg
        val myId = profile?.deviceId ?: return
        if (m.from.isEmpty() || m.from == myId) return
        val ip = r.address.hostAddress ?: return

        if (m.type == MsgType.BYE) { peers.markOffline(m.from); return }
        peers.upsert(m, ip)
        if (m.type == MsgType.HELLO) {
            if (m.reply) control.send(baseMsg(MsgType.HELLO), r.address)
            return
        }
        val peer = peers.get(m.from) ?: Peer.fromMessage(m, ip)
        dispatch(m, peer)
    }

    /** Messages relayed by the NQ Call server (internet mode). */
    fun onServerMessage(m: ControlMessage, fromNo: Int) {
        if (m.code.isNotBlank() && m.code.equals(server.myCode, ignoreCase = true)) return
        val known = peers.get(m.from)
        val peer = (known ?: Peer.fromMessage(m, "")).copy(
            via = Via.SERVER,
            relayNo = if (fromNo > 0) fromNo else known?.relayNo ?: 0,
            online = true
        )
        dispatch(m, peer)
    }

    private fun dispatch(m: ControlMessage, peer: Peer) {
        when (m.type) {
            MsgType.NOTIFY -> {
                val t = m.text.orEmpty()
                Notifications.showAlert(context, m.name, t)
                tones.alert()
                toast("تنبيه من ${m.name}: $t")
            }
            MsgType.INVITE, MsgType.ACCEPT, MsgType.REJECT, MsgType.BUSY, MsgType.END -> calls.onMessage(m, peer)
            MsgType.PTT_START, MsgType.PTT_END -> ptt.onMessage(m, peer)
            MsgType.VM_START, MsgType.VM_END -> m.callId?.let { voicemail.onMessage(m.type, it, peer, m.text) }
        }
    }

    // ---------------------------------------------------------------- internet mode

    /** First run: the company server is filled in and switched on. Everything stays editable in Settings. */
    private fun defaultServerConfig(p: ProfileEntity) = ServerConfigEntity(
        url = DEFAULT_SERVER_URL,
        employeeCode = p.code.ifBlank { DEFAULT_SERVER_CODE },
        pin = DEFAULT_SERVER_PIN,
        enabled = true
    )

    fun saveServerConfig(cfg: ServerConfigEntity) {
        scope.launch {
            db.serverConfigDao().upsert(cfg)
            if (_connection.value.running) server.start(cfg)
        }
    }

    private suspend fun beaconLoop() {
        while (scope.isActive) {
            control.broadcast(baseMsg(MsgType.HELLO))
            try {
                db.manualPeerDao().getAll().forEach { control.send(baseMsg(MsgType.HELLO, reply = true), it.ip) }
            } catch (_: Exception) {}
            val ip = NetUtils.localIpv4()
            if (ip != _connection.value.ip) _connection.update { it.copy(ip = ip) }
            delay(BEACON_MS)
        }
    }

    // ---------------------------------------------------------------- manual IP

    fun addManualPeer(ip: String): Boolean {
        val clean = ip.trim()
        if (!NetUtils.isValidIpv4(clean)) { toast("عنوان IP غير صحيح"); return false }
        scope.launch {
            db.manualPeerDao().insert(ManualPeerEntity(clean))
            control.send(baseMsg(MsgType.HELLO, reply = true), clean)
        }
        toast("جاري الاتصال بـ $clean")
        return true
    }

    fun removeManualPeer(ip: String) {
        scope.launch { db.manualPeerDao().delete(ip) }
    }

    // ---------------------------------------------------------------- logging/helpers

    fun logCall(peer: Peer?, direction: CallDirection, startedAt: Long, durationSec: Int, nameOverride: String? = null) {
        scope.launch {
            db.callLogDao().insert(
                CallLogEntity(
                    peerDeviceId = peer?.deviceId ?: "",
                    peerName = nameOverride ?: peer?.name ?: "",
                    peerDepartment = peer?.department ?: "",
                    direction = direction.name,
                    startedAt = startedAt,
                    durationSec = durationSec
                )
            )
        }
    }

    fun toast(msg: String) { _events.tryEmit(msg) }

    private fun startNsd(p: ProfileEntity) {
        nsd?.stop()
        nsd = NsdDiscovery(context, scope) { host ->
            control.send(baseMsg(MsgType.HELLO, reply = true), host)
        }.also {
            it.start(
                serviceName = "NQ-" + p.deviceId.take(8),
                attrs = mapOf("id" to p.deviceId, "name" to p.name, "dept" to p.department)
            )
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return NetUtils.localIpv4() != null
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun registerNetworkCallback() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _connection.update { it.copy(wifi = true) }
                scope.launch {
                    delay(1200)
                    _connection.update { it.copy(ip = NetUtils.localIpv4()) }
                    profile?.let { startNsd(it) }
                    control.broadcast(baseMsg(MsgType.HELLO, reply = true))
                    server.nudge()
                }
            }

            override fun onLost(network: Network) {
                _connection.update { it.copy(wifi = false, ip = NetUtils.localIpv4()) }
                peers.markAllOffline()
                toast("انقطع الاتصال بشبكة Wi-Fi")
            }
        }
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb
            )
            netCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        netCallback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCallback = null
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wm.createMulticastLock("nq-multicast").apply { setReferenceCounted(false); acquire() }
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "nq-wifi").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        try { multicastLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        multicastLock = null; wifiLock = null
    }

    companion object {
        private const val TAG = "NQEngine"
        const val BEACON_MS = 3000L
        const val PEER_TIMEOUT_MS = 10_000L
        const val DEFAULT_SERVER_URL = "https://nqcallptt.premiumasp.net"
        const val DEFAULT_SERVER_CODE = "1"
        const val DEFAULT_SERVER_PIN = "123456"
    }
}
