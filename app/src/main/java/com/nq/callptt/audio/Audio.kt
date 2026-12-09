package com.nq.callptt.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.media.Ringtone
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.nq.callptt.net.Ports
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.TreeMap

private const val TAG = "NQAudio"

object AudioConfig {
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000   // 320
    const val FRAME_BYTES = FRAME_SAMPLES * 2                 // 640 (PCM16 mono)
}

/** Header: magic(1) kind(1) stream(4) seq(4) + PCM payload. */
object AudioPacket {
    private const val MAGIC: Byte = 0x4E
    const val KIND_CALL = 1
    const val KIND_PTT = 2
    const val KIND_VM = 3
    private const val HEADER = 10

    class Parsed(val kind: Int, val stream: Int, val seq: Int, val pcm: ByteArray)

    fun build(kind: Int, stream: Int, seq: Int, pcm: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(HEADER + pcm.size)
        b.put(MAGIC); b.put(kind.toByte()); b.putInt(stream); b.putInt(seq); b.put(pcm)
        return b.array()
    }

    fun parse(data: ByteArray, len: Int): Parsed? {
        if (len <= HEADER || data[0] != MAGIC) return null
        val b = ByteBuffer.wrap(data, 0, len)
        b.get()
        val kind = b.get().toInt()
        val stream = b.int
        val seq = b.int
        val pcm = ByteArray(len - HEADER)
        b.get(pcm)
        return Parsed(kind, stream, seq, pcm)
    }
}

/** Reorders packets by sequence, absorbs network jitter, drops late frames. */
class JitterBuffer(private val prebufferFrames: Int = 3, private val maxFrames: Int = 12) {
    private val frames = TreeMap<Int, ByteArray>()
    private var nextSeq = -1
    private var playing = false
    private val lock = Any()

    fun put(seq: Int, data: ByteArray) {
        synchronized(lock) {
            if (playing && seq < nextSeq) {
                if (nextSeq - seq > 500) reset() else return   // late packet, or sender restarted
            }
            frames[seq] = data
            while (frames.size > maxFrames) {
                frames.pollFirstEntry()
                if (playing) nextSeq = frames.firstKey()
            }
        }
    }

    /** Returns next frame, or null for loss / underrun (caller plays concealment). */
    fun take(): ByteArray? {
        synchronized(lock) {
            if (!playing) {
                if (frames.size < prebufferFrames) return null
                playing = true
                nextSeq = frames.firstKey()
            }
            if (frames.isEmpty()) {
                playing = false          // underrun → re-buffer
                return null
            }
            val first = frames.firstKey()
            if (first - nextSeq > 25) nextSeq = first
            val d = frames.remove(nextSeq)
            nextSeq++
            return d
        }
    }

    fun isPlaying(): Boolean = synchronized(lock) { playing }

    private fun reset() {
        frames.clear(); nextSeq = -1; playing = false
    }
}

class AudioPlayer(private val buffer: JitterBuffer, private val forCall: Boolean) {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        running = true
        thread = Thread({ loop() }, "nq-player").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(400)
        thread = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        if (!forCall) RadioFx.reset()
        val minBuf = AudioTrack.getMinBufferSize(
            AudioConfig.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(if (forCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(AudioConfig.SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, AudioConfig.FRAME_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack init", e); return
        }
        val silence = ByteArray(AudioConfig.FRAME_BYTES)
        var last: ByteArray? = null
        var lostRun = 0
        try {
            track.play()
            while (running) {
                val f = buffer.take()?.let { RadioFx.process(it, forCall) }
                if (f != null) {
                    track.write(f, 0, f.size); last = f; lostRun = 0
                } else {
                    val l = last
                    // Packet-loss concealment: repeat last frame once at half volume, then silence.
                    if (l != null && lostRun == 0 && buffer.isPlaying()) {
                        val a = attenuate(l); track.write(a, 0, a.size)
                    } else {
                        track.write(silence, 0, silence.size)
                    }
                    lostRun++
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "player", e)
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }

    private fun attenuate(src: ByteArray): ByteArray {
        val out = ByteArray(src.size)
        var i = 0
        while (i < src.size - 1) {
            val s = ((src[i + 1].toInt() shl 8) or (src[i].toInt() and 0xFF)).toShort().toInt() / 2
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }
}

class AudioCapture(private val context: Context, private val onFrame: (ByteArray) -> Unit) {
    @Volatile var muted = false
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        running = true
        thread = Thread({ loop() }, "nq-capture").apply { start() }
        return true
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(
            AudioConfig.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, AudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, AudioConfig.FRAME_BYTES * 4)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init", e); return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return }

        val effects = mutableListOf<AudioEffect>()
        try {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.let { it.enabled = true; effects.add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.let { it.enabled = true; effects.add(it) }
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId)?.let { it.enabled = true; effects.add(it) }
        } catch (_: Exception) {}

        try {
            rec.startRecording()
            val buf = ByteArray(AudioConfig.FRAME_BYTES)
            while (running) {
                var off = 0
                while (off < buf.size && running) {
                    val n = rec.read(buf, off, buf.size - off)
                    if (n < 0) { Thread.sleep(10); break }
                    off += n
                }
                if (off < buf.size) continue
                if (muted) java.util.Arrays.fill(buf, 0.toByte())
                onFrame(buf)
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            effects.forEach { try { it.release() } catch (_: Exception) {} }
        }
    }
}

/** Dedicated UDP socket for audio frames (marked as EF/voice for Wi-Fi QoS). */
class AudioTransport {
    @Volatile private var socket: DatagramSocket? = null
    @Volatile var onPacket: ((AudioPacket.Parsed, InetAddress) -> Unit)? = null

    fun open() {
        close()
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(Ports.AUDIO))
            receiveBufferSize = 256 * 1024
            try { trafficClass = 0xB8 } catch (_: Exception) {}
        }
        socket = s
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(2048)
            while (!s.isClosed) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    AudioPacket.parse(p.data, p.length)?.let { onPacket?.invoke(it, p.address) }
                } catch (e: Exception) {
                    if (s.isClosed) break
                }
            }
        }, "nq-audio-rx").apply { isDaemon = true; start() }
    }

    fun send(data: ByteArray, to: InetAddress) {
        try { socket?.send(DatagramPacket(data, data.size, to, Ports.AUDIO)) } catch (_: Exception) {}
    }

    fun close() {
        socket?.close(); socket = null
    }
}

class AudioRouter(context: Context) {
    private val am = context.getSystemService(AudioManager::class.java)

    @Volatile private var ownCall = false

    /** True while the phone is in a normal SIM call or another app's VoIP call (WhatsApp, etc.). */
    fun inExternalCall(): Boolean {
        if (ownCall) return false
        val m = try { am.mode } catch (_: Exception) { return false }
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    }

    fun enterCall(speaker: Boolean) {
        ownCall = true
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(speaker)
    }

    @Suppress("DEPRECATION")
    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            am.isSpeakerphoneOn = on
        }
    }

    @Suppress("DEPRECATION")
    fun exitCall() {
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else am.isSpeakerphoneOn = false
        am.mode = AudioManager.MODE_NORMAL
        ownCall = false
    }
}

class Tones(private val context: Context) {
    private val beeper = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (_: Exception) { null }
    private val callTone = try { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80) } catch (_: Exception) { null }

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    val settings = ToneSettings(context)
    private val ring = RingPlayer(context, settings)

    // Walkie-talkie tones — style chosen in Settings (police radio / simple beep / silent)
    fun pttStart() = when (settings.ptt) {
        ToneSettings.PTT_POLICE -> RadioFx.talkPermit()
        ToneSettings.PTT_BEEP -> RadioFx.play(ToneSynth.simpleBeep(high = true))
        else -> Unit
    }
    fun pttEnd() = when (settings.ptt) {
        ToneSettings.PTT_BEEP -> RadioFx.play(ToneSynth.simpleBeep(high = false))
        else -> Unit
    }
    fun rxStart() = when (settings.ptt) {
        ToneSettings.PTT_POLICE -> RadioFx.squelchOpen()
        ToneSettings.PTT_BEEP -> RadioFx.play(ToneSynth.simpleBeep(high = true))
        else -> Unit
    }
    fun rxEnd() = when (settings.ptt) {
        ToneSettings.PTT_POLICE -> RadioFx.rxEnd()
        ToneSettings.PTT_BEEP -> RadioFx.play(ToneSynth.simpleBeep(high = false))
        else -> Unit
    }

    fun alert() {
        RadioFx.play(ToneSynth.alert(settings.alert))
        vibrator?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Settings previews. */
    fun previewRing(id: String) = ring.start(id, previewMs = 4000)
    fun stopPreview() = ring.stop()
    fun previewAlert(id: String) = RadioFx.play(ToneSynth.alert(id))
    fun previewPtt(id: String) = when (id) {
        ToneSettings.PTT_POLICE -> RadioFx.talkPermit()
        ToneSettings.PTT_BEEP -> RadioFx.play(ToneSynth.simpleBeep(high = true))
        else -> Unit
    }

    fun startRingback() { callTone?.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
    fun stopRingback() { callTone?.stopTone() }

    fun startRinging() {
        ring.start()
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
    }

    fun stopRinging() {
        ring.stop()
        vibrator?.cancel()
    }
}
