package com.nq.callptt.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** A selectable sound. [id] is what gets saved in settings. */
data class ToneOption(val id: String, val label: String)

/** User's tone choices, saved in SharedPreferences (no database migration needed). */
class ToneSettings(context: Context) {
    private val sp = context.getSharedPreferences("nq_tones", Context.MODE_PRIVATE)

    var ring: String
        get() = sp.getString("ring", RING_SYSTEM) ?: RING_SYSTEM
        set(v) { sp.edit().putString("ring", v).apply() }

    /** Ringtone picked from the phone's own list (used when ring == RING_CUSTOM). */
    var customRingUri: String?
        get() = sp.getString("ring_uri", null)
        set(v) { sp.edit().putString("ring_uri", v).apply() }
    var customRingName: String?
        get() = sp.getString("ring_name", null)
        set(v) { sp.edit().putString("ring_name", v).apply() }

    var ptt: String
        get() = sp.getString("ptt", PTT_POLICE) ?: PTT_POLICE
        set(v) { sp.edit().putString("ptt", v).apply() }

    var alert: String
        get() = sp.getString("alert", ALERT_BEEP) ?: ALERT_BEEP
        set(v) { sp.edit().putString("alert", v).apply() }

    companion object {
        const val RING_SYSTEM = "system"
        const val RING_CUSTOM = "custom"
        const val PTT_POLICE = "police"
        const val PTT_BEEP = "beep"
        const val PTT_NONE = "none"
        const val ALERT_BEEP = "beep"
        const val ALERT_DOUBLE = "double"
        const val ALERT_RADIO = "radio"

        val RINGS = listOf(
            ToneOption(RING_SYSTEM, "نغمة الجهاز الافتراضية"),
            ToneOption("classic", "تليفون كلاسيك"),
            ToneOption("siren", "سارينة بوليس"),
            ToneOption("radio", "لاسلكي (MDC)"),
            ToneOption("pulse", "نبضات سريعة"),
            ToneOption("soft", "هادئة"),
            ToneOption(RING_CUSTOM, "اختيار من نغمات الجهاز…")
        )
        val PTTS = listOf(
            ToneOption(PTT_POLICE, "لاسلكي بوليس"),
            ToneOption(PTT_BEEP, "صفارة بسيطة"),
            ToneOption(PTT_NONE, "بدون صوت")
        )
        val ALERTS = listOf(
            ToneOption(ALERT_BEEP, "صفارة"),
            ToneOption(ALERT_DOUBLE, "جرس مزدوج"),
            ToneOption(ALERT_RADIO, "لاسلكي")
        )
    }
}

/** Synthesised ringtones / alerts — no audio files needed in the APK. */
object ToneSynth {
    private const val SR = 16000

    private fun sine(buf: ShortArray, startMs: Int, ms: Int, f1: Double, f2: Double = 0.0, amp: Double = 0.4) {
        val s0 = RadioFx.at(startMs); val n = RadioFx.at(ms)
        for (i in 0 until n) {
            val idx = s0 + i; if (idx >= buf.size) return
            val env = when { i < 80 -> i / 80.0; i > n - 80 -> (n - i) / 80.0; else -> 1.0 }
            var v = sin(2 * PI * f1 * i / SR)
            if (f2 > 0) v = (v + sin(2 * PI * f2 * i / SR)) / 2
            buf[idx] = RadioFx.clip(buf[idx] + v * amp * env * 32767)
        }
    }

    private fun bell(buf: ShortArray, startMs: Int, ms: Int, f: Double, amp: Double = 0.45) {
        val s0 = RadioFx.at(startMs); val n = RadioFx.at(ms)
        for (i in 0 until n) {
            val idx = s0 + i; if (idx >= buf.size) return
            val t = i.toDouble() / SR
            val env = exp(-t * 5) * (if (i < 40) i / 40.0 else 1.0)
            val v = sin(2 * PI * f * t) * 0.7 + sin(2 * PI * f * 2.01 * t) * 0.2 + sin(2 * PI * f * 3.0 * t) * 0.1
            buf[idx] = RadioFx.clip(buf[idx] + v * amp * env * 32767)
        }
    }

    /** One cycle of a looping ringtone (silence included). */
    fun ringCycle(id: String): ShortArray = when (id) {
        "classic" -> ShortArray(RadioFx.at(3000)).also {
            sine(it, 0, 400, 400.0, 450.0); sine(it, 600, 400, 400.0, 450.0)
        }
        "siren" -> ShortArray(RadioFx.at(2000)).also { b ->
            // Wail: 650 → 1450 → 650 Hz
            var ph = 0.0
            for (i in b.indices) {
                val x = i.toDouble() / b.size
                val f = 650 + 800 * (if (x < 0.5) x * 2 else (1 - x) * 2)
                ph += 2 * PI * f / SR
                b[i] = RadioFx.clip(sin(ph) * 0.4 * 32767)
            }
        }
        "radio" -> ShortArray(RadioFx.at(1600)).also {
            RadioFx.mdc(it, 0, 190, 0.35, 7L)
            RadioFx.mdc(it, RadioFx.at(300), 190, 0.35, 11L)
        }
        "pulse" -> ShortArray(RadioFx.at(1400)).also {
            sine(it, 0, 90, 1000.0); sine(it, 160, 90, 1000.0); sine(it, 320, 90, 1000.0)
        }
        "soft" -> ShortArray(RadioFx.at(2600)).also {
            bell(it, 0, 900, 523.25); bell(it, 250, 900, 659.25); bell(it, 500, 1200, 783.99)
        }
        else -> ShortArray(RadioFx.at(1000))
    }

    fun alert(id: String): ShortArray = when (id) {
        ToneSettings.ALERT_DOUBLE -> ShortArray(RadioFx.at(900)).also { bell(it, 0, 600, 880.0); bell(it, 250, 650, 660.0) }
        ToneSettings.ALERT_RADIO -> ShortArray(RadioFx.at(260)).also { RadioFx.mdc(it, 0, 200, 0.35, 3L) }
        else -> ShortArray(RadioFx.at(320)).also { sine(it, 0, 300, 1200.0, amp = 0.35) }
    }

    fun simpleBeep(high: Boolean): ShortArray =
        ShortArray(RadioFx.at(110)).also { sine(it, 0, 100, if (high) 1400.0 else 900.0, amp = 0.3) }
}

/** Plays the chosen incoming-call ringtone on loop until stopped (or once, for a preview). */
class RingPlayer(private val context: Context, private val settings: ToneSettings) {
    private var track: AudioTrack? = null
    private var system: Ringtone? = null
    private val main = Handler(Looper.getMainLooper())
    private var stopTask: Runnable? = null

    @Synchronized
    fun start(id: String = settings.ring, previewMs: Long = 0) {
        stop()
        when (id) {
            ToneSettings.RING_SYSTEM, ToneSettings.RING_CUSTOM -> {
                val uri = if (id == ToneSettings.RING_CUSTOM) settings.customRingUri?.let(Uri::parse) else null
                playSystem(uri ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
            }
            else -> playSynth(ToneSynth.ringCycle(id))
        }
        if (previewMs > 0) stopTask = Runnable { stop() }.also { main.postDelayed(it, previewMs) }
    }

    private fun playSystem(uri: Uri) {
        try {
            system = RingtoneManager.getRingtone(context, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        } catch (_: Exception) {}
    }

    private fun playSynth(pcm: ShortArray) {
        try {
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            t.write(pcm, 0, pcm.size)
            t.setLoopPoints(0, pcm.size, -1)
            t.play()
            track = t
        } catch (_: Exception) {}
    }

    @Synchronized
    fun stop() {
        stopTask?.let { main.removeCallbacks(it) }; stopTask = null
        try { system?.stop() } catch (_: Exception) {}
        system = null
        track?.let { t -> try { t.stop() } catch (_: Exception) {}; t.release() }
        track = null
    }

    private companion object { const val SR = 16000 }
}
