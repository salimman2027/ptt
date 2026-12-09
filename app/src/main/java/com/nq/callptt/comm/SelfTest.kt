package com.nq.callptt.comm

import com.nq.callptt.audio.AudioCapture
import com.nq.callptt.audio.AudioConfig
import com.nq.callptt.audio.AudioPacket
import com.nq.callptt.audio.AudioPlayer
import com.nq.callptt.audio.JitterBuffer
import com.nq.callptt.service.Notifications
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.sqrt

data class SelfTestState(
    val recording: Boolean = false,
    val playing: Boolean = false,
    val level: Float = 0f,          // 0..1 live mic level
    val seconds: Int = 0,
    val heardVoice: Boolean? = null // after a recording: did the mic pick up anything?
)

/**
 * Test with nobody else online: record your voice, then hear it back through the exact same
 * path a real walkie-talkie message takes (packet → jitter buffer → player → radio effect + tones).
 */
class SelfTest(private val e: CommEngine) {
    private val _state = MutableStateFlow(SelfTestState())
    val state: StateFlow<SelfTestState> = _state.asStateFlow()

    private val frames = ArrayList<ByteArray>()
    private var capture: AudioCapture? = null
    private var player: AudioPlayer? = null
    private var job: Job? = null
    private var peak = 0f

    private fun busy(): Boolean {
        if (e.calls.isBusy || e.ptt.isActive()) { e.toast("أنهِ المكالمة أو اللاسلكي أولاً"); return true }
        return false
    }

    fun startRecording(): Boolean {
        if (_state.value.recording || _state.value.playing || busy()) return false
        synchronized(frames) { frames.clear() }
        peak = 0f
        val cap = AudioCapture(e.context) { f ->
            val copy = f.copyOf()
            val lvl = rms(copy)
            if (lvl > peak) peak = lvl
            val full = synchronized(frames) { frames.add(copy); frames.size >= MAX_FRAMES }
            _state.value = _state.value.copy(level = lvl, seconds = frames.size * AudioConfig.FRAME_MS / 1000)
            if (full) e.scope.launch { stopAndPlay() }
        }
        if (!cap.start()) { e.toast("لا توجد صلاحية للميكروفون — اسمح بها من إعدادات الهاتف"); return false }
        e.tones.pttStart()
        capture = cap
        _state.value = SelfTestState(recording = true)
        return true
    }

    fun stopAndPlay() {
        val cap = capture ?: return
        capture = null
        cap.stop()
        e.tones.pttEnd()
        val recorded = synchronized(frames) { ArrayList(frames) }
        val heard = peak > 0.02f
        if (recorded.size < 10) {
            _state.value = SelfTestState(heardVoice = heard)
            e.toast("التسجيل قصير جداً — اضغط مع الاستمرار وتكلم")
            return
        }
        _state.value = SelfTestState(playing = true, heardVoice = heard)
        job = e.scope.launch {
            delay(400)
            e.tones.rxStart()
            delay(300)
            // Send each frame through the real packet format, like it came over the network
            val jb = JitterBuffer(prebufferFrames = 4, maxFrames = recorded.size + 10)
            val stream = 0x5E1F
            recorded.forEachIndexed { i, f ->
                val p = AudioPacket.parse(AudioPacket.build(AudioPacket.KIND_PTT, stream, i, f), f.size + 10)
                if (p != null) jb.put(p.seq, p.pcm)
            }
            val pl = AudioPlayer(jb, forCall = false).also { it.start() }
            player = pl
            delay(recorded.size.toLong() * AudioConfig.FRAME_MS + 300)
            pl.stop(); player = null
            e.tones.rxEnd()
            _state.value = _state.value.copy(playing = false, level = 0f)
        }
    }

    fun cancel() {
        capture?.stop(); capture = null
        job?.cancel(); job = null
        player?.stop(); player = null
        _state.value = SelfTestState()
    }

    /** Shows the "غير متاح" message exactly as a caller would receive it. */
    fun previewUnavailable() {
        Notifications.showAlert(e.context, e.profile?.name ?: "تجربة", CallController.UNAVAILABLE_TEXT)
        e.tones.alert()
    }

    private fun rms(f: ByteArray): Float {
        var sum = 0.0
        val n = f.size / 2
        for (i in 0 until n) {
            val s = ((f[i * 2 + 1].toInt() shl 8) or (f[i * 2].toInt() and 0xFF)).toShort() / 32768.0
            sum += s * s
        }
        return (sqrt(sum / n) * 4).coerceAtMost(1.0).toFloat()
    }

    companion object { const val MAX_FRAMES = 10_000 / AudioConfig.FRAME_MS } // 10 seconds
}
