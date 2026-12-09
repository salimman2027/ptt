package com.nq.callptt.comm

import android.util.Log
import com.nq.callptt.audio.AudioPacket
import com.nq.callptt.data.ServerConfigEntity
import com.nq.callptt.net.ControlMessage
import com.nq.callptt.net.Peer
import com.nq.callptt.net.Via
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

sealed interface ServerStatus {
    data object Disabled : ServerStatus
    data object Connecting : ServerStatus
    data class Connected(val name: String, val department: String) : ServerStatus
    data class Error(val message: String, val retrying: Boolean) : ServerStatus
}

/**
 * Internet mode: one WebSocket to the standalone NQ Call server.
 * Text frames carry presence + signaling, binary frames carry audio. Reconnects with backoff.
 */
class ServerLink(private val e: CommEngine) {
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _status = MutableStateFlow<ServerStatus>(ServerStatus.Disabled)
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var cfg: ServerConfigEntity? = null
    @Volatile private var generation = 0
    @Volatile private var authed = false
    @Volatile var myCode: String = ""
        private set
    private var reconnectJob: Job? = null
    private var attempt = 0

    val isConnected: Boolean get() = authed && ws != null

    @Synchronized
    fun start(config: ServerConfigEntity?) {
        stop()
        if (config == null || !config.enabled || config.url.isBlank() || config.employeeCode.isBlank()) {
            _status.value = ServerStatus.Disabled
            return
        }
        cfg = config
        attempt = 0
        connect()
    }

    @Synchronized
    fun stop() {
        generation++
        reconnectJob?.cancel(); reconnectJob = null
        ws?.close(1000, "bye"); ws = null
        authed = false
        cfg = null
        e.peers.clearServer()
        _status.value = ServerStatus.Disabled
    }

    /** Called when the device's network changes, to reconnect immediately instead of waiting for backoff. */
    @Synchronized
    fun nudge() {
        if (cfg != null && !authed) { attempt = 0; reconnectJob?.cancel(); connect() }
    }

    @Synchronized
    private fun connect() {
        val c = cfg ?: return
        val url = normalizeUrl(c.url) ?: run {
            _status.value = ServerStatus.Error("عنوان السيرفر غير صحيح", retrying = false); return
        }
        val gen = ++generation
        authed = false
        _status.value = ServerStatus.Connecting
        val request = try { Request.Builder().url(url).build() } catch (ex: Exception) {
            _status.value = ServerStatus.Error("عنوان السيرفر غير صحيح", retrying = false); return
        }
        ws = client.newWebSocket(request, Listener(gen, c))
    }

    private fun scheduleReconnect(gen: Int, reason: String) {
        synchronized(this) {
            if (gen != generation || cfg == null) return
            ws = null
            authed = false
            e.peers.clearServer()
            _status.value = ServerStatus.Error(reason, retrying = true)
            val wait = (1000L shl minOf(attempt, 4)).coerceAtMost(15_000L)   // 1s,2s,4s,8s,15s
            attempt++
            reconnectJob?.cancel()
            reconnectJob = e.scope.launch {
                delay(wait)
                synchronized(this@ServerLink) { if (gen == generation) connect() }
            }
        }
    }

    // ------------------------------------------------------------------ sending

    fun relay(toCode: String, msg: ControlMessage) {
        val w = ws ?: return
        if (!authed) return
        w.send(JSONObject().put("op", "relay").put("to", toCode).put("msg", msg.toJson()).toString())
    }

    /** Binary: 'A' | n | n × int32 target | audio packet. Drops frames if the uplink is congested. */
    fun sendAudio(targets: IntArray, packet: ByteArray) {
        val w = ws ?: return
        if (!authed || targets.isEmpty()) return
        if (w.queueSize() > MAX_QUEUE_BYTES) return
        val n = minOf(targets.size, 255)
        val b = ByteBuffer.allocate(2 + 4 * n + packet.size)
        b.put(0x41.toByte()); b.put(n.toByte())
        for (i in 0 until n) b.putInt(targets[i])
        b.put(packet)
        w.send(b.array().toByteString())
    }

    // ------------------------------------------------------------------ receiving

    private inner class Listener(private val gen: Int, private val c: ServerConfigEntity) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (gen != generation) { webSocket.close(1000, null); return }
            val p = e.profile
            webSocket.send(
                JSONObject()
                    .put("op", "auth")
                    .put("code", c.employeeCode.trim())
                    .put("secret", c.pin)
                    .put("deviceId", p?.deviceId ?: "")
                    .put("deviceName", p?.deviceName ?: "")
                    .toString()
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            val o = try { JSONObject(text) } catch (_: Exception) { return }
            when (o.optString("op")) {
                "auth_ok" -> {
                    authed = true
                    attempt = 0
                    myCode = o.optString("code")
                    e.peers.myCodes = setOfNotNull(myCode, e.profile?.code)
                    _status.value = ServerStatus.Connected(o.optString("name"), o.optString("dept"))
                }
                "auth_fail" -> {
                    synchronized(this@ServerLink) {
                        if (gen == generation) {
                            generation++   // do not auto-retry wrong credentials
                            authed = false
                            _status.value = ServerStatus.Error(o.optString("reason", "فشل الدخول"), retrying = false)
                        }
                    }
                    e.toast("السيرفر: " + o.optString("reason", "فشل الدخول"))
                }
                "kicked" -> {
                    synchronized(this@ServerLink) {
                        if (gen == generation) {
                            generation++
                            authed = false
                            e.peers.clearServer()
                            _status.value = ServerStatus.Error(o.optString("reason"), retrying = false)
                        }
                    }
                    e.toast(o.optString("reason"))
                }
                "presence" -> {
                    val arr = o.optJSONArray("peers") ?: return
                    val list = ArrayList<Peer>(arr.length())
                    for (i in 0 until arr.length()) {
                        val j = arr.getJSONObject(i)
                        val code = j.optString("code")
                        if (code.isBlank()) continue
                        list += Peer(
                            deviceId = "srv:$code",
                            name = j.optString("name", code),
                            code = code,
                            department = j.optString("dept"),
                            deviceName = j.optString("device"),
                            ip = "",
                            lastSeen = 0L,
                            online = j.optBoolean("online"),
                            via = Via.SERVER,
                            relayNo = j.optInt("no")
                        )
                    }
                    e.peers.setServerPeers(list)
                }
                "msg" -> {
                    val m = o.optJSONObject("msg")?.let { ControlMessage.fromJson(it) } ?: return
                    e.onServerMessage(m, o.optInt("fromNo"))
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (gen != generation) return
            val data = bytes.toByteArray()
            AudioPacket.parse(data, data.size)?.let { e.onAudioPacket(it) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            scheduleReconnect(gen, "انقطع الاتصال بالسيرفر")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w("NQServer", "ws failure", t)
            scheduleReconnect(gen, "تعذر الوصول للسيرفر — إعادة المحاولة")
        }
    }

    companion object {
        private const val MAX_QUEUE_BYTES = 48_000L   // ~1.5 s of audio

        /** Accepts "nq.example.com", "https://nq.example.com", "wss://…/ws" and returns a ws(s) URL ending in /ws. */
        fun normalizeUrl(raw: String): String? {
            var u = raw.trim().trimEnd('/')
            if (u.isEmpty()) return null
            u = when {
                u.startsWith("https://", true) -> "wss://" + u.substring(8)
                u.startsWith("http://", true) -> "ws://" + u.substring(7)
                u.startsWith("wss://", true) || u.startsWith("ws://", true) -> u
                else -> "wss://$u"
            }
            if (!u.endsWith("/ws")) u += "/ws"
            return u
        }
    }
}
