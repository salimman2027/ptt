package com.nq.callptt.comm

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.nq.callptt.audio.AudioCapture
import com.nq.callptt.audio.AudioConfig
import com.nq.callptt.audio.AudioPacket
import com.nq.callptt.net.MsgType
import com.nq.callptt.net.Peer
import com.nq.callptt.service.Notifications
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.TreeMap
import java.util.UUID

data class Voicemail(
    val id: String,
    val fromName: String,
    val fromDeviceId: String,
    val ts: Long,
    val durationSec: Int,
    val file: String,
    val heard: Boolean
)

/** What's playing right now: which message, paused or not, and where we are in it. */
data class VmPlayback(val id: String, val paused: Boolean, val posMs: Int, val durMs: Int)

/** Caller side: the person we tried is busy, so we can leave them a message. */
data class VoicemailSend(
    val peer: Peer, val recording: Boolean = false, val startedAt: Long = 0, val toSelf: Boolean = false,
    /** What the other side said, e.g. "مشغول حالياً — هكلمك بعد شوية". */
    val note: String? = null
)

/**
 * Voice messages ("سيب رسالة"): when someone calls you while you're on another call, they record a
 * message that streams to your phone over the same route as walkie-talkie audio (LAN or server)
 * and is saved as a WAV file you can play later from the History tab.
 */
class VoicemailManager(private val e: CommEngine) {
    private val dir = File(e.context.filesDir, "voicemail").apply { mkdirs() }
    private val sp = e.context.getSharedPreferences("nq_voicemail", Context.MODE_PRIVATE)

    private val _list = MutableStateFlow(load())
    val list: StateFlow<List<Voicemail>> = _list.asStateFlow()

    private val _send = MutableStateFlow<VoicemailSend?>(null)
    val send: StateFlow<VoicemailSend?> = _send.asStateFlow()

    private val _playback = MutableStateFlow<VmPlayback?>(null)
    val playback: StateFlow<VmPlayback?> = _playback.asStateFlow()

    // ------------------------------------------------------------------ sending

    private var capture: AudioCapture? = null
    private var txId = ""
    private var txSeq = 0
    private var txLimit: Job? = null

    /** Called when the person we called answered BUSY and supports voice messages. */
    fun offer(peer: Peer, note: String? = null) { _send.value = VoicemailSend(peer, note = note) }

    /** Test with nobody online: record a message to yourself; it lands in your own list. */
    fun offerSelfTest() {
        val p = e.profile ?: return
        _send.value = VoicemailSend(
            Peer(p.deviceId, "${p.name} (تجربة)", p.code, p.department, p.deviceName, "127.0.0.1", System.currentTimeMillis(), true),
            toSelf = true
        )
    }
    private var selfRx: Rx? = null

    fun dismissOffer() { if (_send.value?.recording != true) _send.value = null }

    fun startRecording(): Boolean {
        val s = _send.value ?: return false
        if (s.recording) return true
        if (e.calls.isBusy || e.ptt.isActive()) { e.toast("أنهِ المكالمة أو اللاسلكي أولاً"); return false }
        val peer = s.peer
        val id = UUID.randomUUID().toString()
        txId = id; txSeq = 0
        if (s.toSelf) {
            val r = Rx(id, peer, id.hashCode()).also { selfRx = it }
            val cap = AudioCapture(e.context) { f -> synchronized(rx) { r.frames[txSeq++] = f.copyOf() } }
            if (!cap.start()) { e.toast("لا توجد صلاحية للميكروفون"); return false }
            e.tones.pttStart()
            capture = cap
            _send.value = s.copy(recording = true, startedAt = System.currentTimeMillis())
            txLimit = e.scope.launch { delay(MAX_MS); stopAndSend() }
            return true
        }
        e.scope.launch { repeat(2) { e.sendTo(peer, MsgType.VM_START, callId = id); delay(80) } }
        val sink = e.audioSink(listOf(peer))
        val stream = id.hashCode()
        val cap = AudioCapture(e.context) { f -> sink(AudioPacket.build(AudioPacket.KIND_VM, stream, txSeq++, f)) }
        if (!cap.start()) { e.toast("لا توجد صلاحية للميكروفون"); return false }
        e.tones.pttStart()
        capture = cap
        _send.value = s.copy(recording = true, startedAt = System.currentTimeMillis())
        txLimit = e.scope.launch {
            delay(MAX_MS)
            e.toast("الحد الأقصى دقيقة — تم الإرسال")
            stopAndSend()
        }
        return true
    }

    fun stopAndSend() {
        val s = _send.value ?: return
        val cap = capture ?: return
        capture = null
        txLimit?.cancel(); txLimit = null
        cap.stop()
        e.tones.pttEnd()
        if (s.toSelf) {
            _send.value = null
            val r = selfRx; selfRx = null
            val ok = r != null && synchronized(rx) { r.frames.size >= 25 }
            if (r != null) synchronized(rx) { finish(r) }
            e.toast(if (ok) "تم حفظ الرسالة التجريبية — هتلاقيها في الرسائل الصوتية" else "الرسالة قصيرة جداً — اضغط مع الاستمرار واتكلم")
            return
        }
        val sec = ((System.currentTimeMillis() - s.startedAt) / 1000).toInt()
        val id = txId
        e.scope.launch {
            delay(150)
            repeat(3) { e.sendTo(s.peer, MsgType.VM_END, callId = id, text = sec.toString()); delay(150) }
        }
        _send.value = null
        if (sec < 1) e.toast("الرسالة قصيرة جداً") else e.toast("تم إرسال رسالة صوتية إلى ${s.peer.name}")
    }

    fun cancelRecording() {
        capture?.stop(); capture = null
        txLimit?.cancel(); txLimit = null
        selfRx = null
        if (txId.isNotEmpty() && _send.value?.toSelf != true) _send.value?.peer?.let { e.sendTo(it, MsgType.VM_END, callId = txId, text = "cancel") }
        _send.value = null
    }

    // ------------------------------------------------------------------ receiving

    private class Rx(val id: String, val peer: Peer, val stream: Int) {
        val frames = TreeMap<Int, ByteArray>()
        @Volatile var last = System.currentTimeMillis()
    }

    private val rx = HashMap<Int, Rx>()   // by stream
    private var watch: Job? = null

    fun onMessage(type: String, id: String, from: Peer, text: String?) {
        synchronized(rx) {
            val stream = id.hashCode()
            when (type) {
                MsgType.VM_START -> if (!rx.containsKey(stream) && !finished.contains(id)) {
                    rx[stream] = Rx(id, from, stream)
                    ensureWatch()
                }
                MsgType.VM_END -> rx.remove(stream)?.let { r ->
                    if (text == "cancel") finished.add(id) else finish(r)
                }
            }
        }
    }

    fun onAudio(p: AudioPacket.Parsed) {
        if (p.kind != AudioPacket.KIND_VM) return
        synchronized(rx) {
            val r = rx[p.stream] ?: return
            if (r.frames.size < MAX_MS / AudioConfig.FRAME_MS + 50) r.frames[p.seq] = p.pcm
            r.last = System.currentTimeMillis()
        }
    }

    private val finished = LinkedHashSet<String>()

    private fun ensureWatch() {
        if (watch?.isActive == true) return
        watch = e.scope.launch {
            while (isActive) {
                delay(1000)
                synchronized(rx) {
                    val now = System.currentTimeMillis()
                    rx.values.filter { now - it.last > 5000 }.forEach { rx.remove(it.stream); finish(it) }
                    if (rx.isEmpty()) return@launch
                }
            }
        }
    }

    /** Caller held: write the frames to a WAV file and tell the user. */
    private fun finish(r: Rx) {
        if (!finished.add(r.id)) return
        if (finished.size > 100) finished.remove(finished.first())
        if (r.frames.size < 25) return   // under half a second — nothing worth keeping
        val ts = System.currentTimeMillis()
        val f = File(dir, "vm_$ts.wav")
        try { writeWav(f, r.frames.values) } catch (_: Exception) { return }
        val vm = Voicemail(
            id = r.id, fromName = r.peer.name, fromDeviceId = r.peer.deviceId, ts = ts,
            durationSec = r.frames.size * AudioConfig.FRAME_MS / 1000, file = f.absolutePath, heard = false
        )
        _list.value = listOf(vm) + _list.value
        save()
        Notifications.showAlert(e.context, r.peer.name, "سابلك رسالة صوتية (${vm.durationSec} ث) — افتح السجل عشان تسمعها")
    }

    private fun writeWav(f: File, frames: Collection<ByteArray>) {
        val dataLen = frames.sumOf { it.size }
        RandomAccessFile(f, "rw").use { out ->
            out.setLength(0)
            val sr = AudioConfig.SAMPLE_RATE
            fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
            out.write("RIFF".toByteArray()); out.write(le32(36 + dataLen)); out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray()); out.write(le32(16)); out.write(le16(1)); out.write(le16(1))
            out.write(le32(sr)); out.write(le32(sr * 2)); out.write(le16(2)); out.write(le16(16))
            out.write("data".toByteArray()); out.write(le32(dataLen))
            frames.forEach { out.write(it) }
        }
    }

    // ------------------------------------------------------------------ playback / list

    private var player: MediaPlayer? = null
    private var ticker: Job? = null

    /** Play from the start, or resume if this message is paused. */
    fun play(vm: Voicemail) {
        val cur = _playback.value
        if (cur != null && cur.id == vm.id && player != null) {
            if (cur.paused) resume()
            return
        }
        stopPlayback()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(vm.file)
                setOnCompletionListener { stopPlayback() }
                prepare(); start()
            }
            player = mp
            _playback.value = VmPlayback(vm.id, paused = false, posMs = 0, durMs = mp.duration.coerceAtLeast(1))
            startTicker()
            updateSession()
            if (!vm.heard) {
                _list.value = _list.value.map { if (it.id == vm.id) it.copy(heard = true) else it }
                save()
            }
        } catch (_: Exception) {
            e.toast("تعذر تشغيل الرسالة")
            stopPlayback()
        }
    }

    /** Side volume key / headset button: pause if playing, continue if paused. */
    fun toggle(): Boolean {
        val st = _playback.value ?: return false
        if (st.paused) resume() else pause()
        return true
    }

    // Headset / Bluetooth play-pause button and lock-screen controls while a message is open
    private var session: android.media.session.MediaSession? = null

    private fun updateSession() {
        val st = _playback.value
        if (st == null) {
            session?.let { it.isActive = false; it.release() }
            session = null
            return
        }
        val s = session ?: android.media.session.MediaSession(e.context, "nq-voicemail").also { ms ->
            ms.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onStop() = stopPlayback()
            })
            session = ms
        }
        s.setPlaybackState(
            android.media.session.PlaybackState.Builder()
                .setActions(
                    android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or
                        android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_STOP
                )
                .setState(
                    if (st.paused) android.media.session.PlaybackState.STATE_PAUSED else android.media.session.PlaybackState.STATE_PLAYING,
                    st.posMs.toLong(), if (st.paused) 0f else 1f
                ).build()
        )
        s.isActive = true
    }

    fun pause() {
        val mp = player ?: return
        try { if (mp.isPlaying) mp.pause() } catch (_: Exception) {}
        _playback.value = _playback.value?.copy(paused = true, posMs = safePos(mp))
        ticker?.cancel()
        updateSession()
    }

    fun resume() {
        val mp = player ?: return
        try { mp.start() } catch (_: Exception) { return }
        _playback.value = _playback.value?.copy(paused = false)
        startTicker()
        updateSession()
    }

    /** Jump to [fraction] (0..1) of the message — works while playing or paused. */
    fun seek(fraction: Float) {
        val mp = player ?: return
        val st = _playback.value ?: return
        val ms = (st.durMs * fraction.coerceIn(0f, 1f)).toInt()
        try { mp.seekTo(ms) } catch (_: Exception) {}
        _playback.value = st.copy(posMs = ms)
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = e.scope.launch {
            while (isActive) {
                val mp = player ?: break
                _playback.value = _playback.value?.copy(posMs = safePos(mp))
                delay(200)
            }
        }
    }

    private fun safePos(mp: MediaPlayer) = try { mp.currentPosition } catch (_: Exception) { 0 }

    fun stopPlayback() {
        ticker?.cancel(); ticker = null
        try { player?.stop() } catch (_: Exception) {}
        player?.release(); player = null
        _playback.value = null
        updateSession()
    }

    fun delete(vm: Voicemail) {
        if (_playback.value?.id == vm.id) stopPlayback()
        File(vm.file).delete()
        _list.value = _list.value.filterNot { it.id == vm.id }
        save()
    }

    private fun save() {
        val a = JSONArray()
        _list.value.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.fromName).put("dev", it.fromDeviceId)
                .put("ts", it.ts).put("dur", it.durationSec).put("file", it.file).put("heard", it.heard))
        }
        sp.edit().putString("list", a.toString()).apply()
    }

    private fun load(): List<Voicemail> = try {
        val a = JSONArray(sp.getString("list", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Voicemail(it.getString("id"), it.optString("name"), it.optString("dev"), it.getLong("ts"),
                it.optInt("dur"), it.getString("file"), it.optBoolean("heard"))
        }.filter { File(it.file).exists() }
    } catch (_: Exception) { emptyList() }

    companion object { const val MAX_MS = 60_000L }
}
