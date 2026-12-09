package com.nq.callptt.audio

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Police-radio style sound (ported from the "ptt-police" build):
 *  - talkPermit: three short 910 Hz beeps when you key up
 *  - squelchOpen: noise burst + MDC-1200 style data burst when someone starts talking
 *  - rxEnd: MDC burst + squelch-tail noise when they release
 *  - process(): band-pass + presence peak + soft clipping on received PTT voice (not on calls)
 */
object RadioFx {
    private const val SR = 16000
    private val rng = Random()

    private val coef = arrayOf(
        hp(300.0, 0.707), hp(250.0, 0.6),
        lp(3200.0, 0.707), lp(3600.0, 0.6),
        peak(2000.0, 0.9, 4.0)
    )
    private val st = Array(5) { DoubleArray(4) }
    private var envGain = 1.0

    // ------------------------------------------------------------- biquad filters (RBJ cookbook)

    private fun norm(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
        doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)

    private fun hp(f: Double, q: Double): DoubleArray {
        val w = 2 * PI * f / SR; val c = cos(w); val al = sin(w) / (2 * q)
        val b = (1 + c) / 2
        return norm(b, -(1 + c), b, 1 + al, -2 * c, 1 - al)
    }

    private fun lp(f: Double, q: Double): DoubleArray {
        val w = 2 * PI * f / SR; val c = cos(w); val al = sin(w) / (2 * q)
        val b = (1 - c) / 2
        return norm(b, 1 - c, b, 1 + al, -2 * c, 1 - al)
    }

    private fun peak(f: Double, q: Double, gainDb: Double): DoubleArray {
        val a = 10.0.pow(gainDb / 40); val w = 2 * PI * f / SR; val c = cos(w); val al = sin(w) / (2 * q)
        return norm(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
    }

    private fun bq(i: Int, x: Double): Double {
        val k = coef[i]; val s = st[i]
        val y = k[0] * x + k[1] * s[0] + k[2] * s[1] - k[3] * s[2] - k[4] * s[3]
        s[1] = s[0]; s[0] = x; s[3] = s[2]; s[2] = y
        return y
    }

    @Synchronized
    fun reset() {
        st.forEach { it.fill(0.0) }
        envGain = 1.0
    }

    /** Radio "colour" for walkie-talkie audio. Calls (forCall = true) pass through untouched. */
    @Synchronized
    fun process(frame: ByteArray, forCall: Boolean): ByteArray {
        if (forCall) return frame
        val n = frame.size / 2
        val out = ByteArray(frame.size)
        var pk = 1e-6
        for (i in 0 until n) {
            val v = abs(sample(frame, i) / 32768.0)
            if (v > pk) pk = v
        }
        val target = min(2.0, 0.6 / pk)
        envGain = if (target < envGain) target else envGain + (target - envGain) * 0.03
        val norm = tanh(1.6)
        for (i in 0 until n) {
            var x = sample(frame, i) / 32768.0 * envGain
            for (f in 0 until 5) x = bq(f, x)
            val y = (tanh(x * 1.6) / norm * 0.9 * 32767.0).roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = (y and 0xFF).toByte()
            out[i * 2 + 1] = ((y shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sample(b: ByteArray, i: Int): Int =
        ((b[i * 2 + 1].toInt() shl 8) or (b[i * 2].toInt() and 0xFF)).toShort().toInt()

    // ------------------------------------------------------------- tone synthesis

    internal fun clip(d: Double): Short = d.coerceIn(-32768.0, 32767.0).toInt().toShort()
    internal fun at(ms: Int) = ms * SR / 1000

    internal fun tone(buf: ShortArray, start: Int, ms: Int, freq: Double, amp: Double) {
        val len = at(ms)
        for (i in 0 until len) {
            val idx = start + i
            if (idx >= buf.size) return
            val env = when {
                i < 64 -> i / 64.0
                i > len - 64 -> (len - i) / 64.0
                else -> 1.0
            }
            buf[idx] = clip(buf[idx] + sin(2 * PI * freq * i / SR) * amp * env * 32767.0)
        }
    }

    internal fun noise(buf: ShortArray, start: Int, ms: Int, amp: Double, decay: Boolean) {
        val len = at(ms)
        var lp = 0.0; var prevLp = 0.0; var hp = 0.0
        for (i in 0 until len) {
            val idx = start + i
            if (idx >= buf.size) return
            lp += ((rng.nextDouble() * 2 - 1) - lp) * 0.45
            hp = (hp + lp - prevLp) * 0.93
            prevLp = lp
            var env = if (decay) (1.0 - i.toDouble() / len).pow(1.6) else 1.0
            if (i < 48) env *= i / 48.0
            if (!decay && i > len - 48) env *= (len - i) / 48.0
            buf[idx] = clip(buf[idx] + hp * amp * env * 32767.0)
        }
    }

    /** MDC-1200-like FSK burst (1200/1800 Hz, 1200 baud). */
    internal fun mdc(buf: ShortArray, start: Int, ms: Int, amp: Double, seed: Long) {
        val r = Random(seed)
        val len = at(ms)
        val spb = SR / 1200.0
        var phase = 0.0
        var bit = true
        for (i in 0 until len) {
            val idx = start + i
            if (idx >= buf.size) return
            val b = (i / spb).toInt()
            if (i == (b * spb).toInt()) bit = if (b < 16) b % 2 == 0 else r.nextBoolean()
            phase += 2 * PI * (if (bit) 1200 else 1800) / SR
            val env = when {
                i < 48 -> i / 48.0
                i > len - 48 -> (len - i) / 48.0
                else -> 1.0
            }
            buf[idx] = clip(buf[idx] + sin(phase) * amp * env * 32767.0)
        }
    }

    @Suppress("DEPRECATION")
    internal fun play(pcm: ShortArray) {
        Thread({
            var track: AudioTrack? = null
            try {
                track = AudioTrack(
                    AudioManager.STREAM_MUSIC, SR, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, pcm.size * 2, AudioTrack.MODE_STATIC
                )
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / SR + 80)
            } catch (_: Throwable) {
            } finally {
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
            }
        }, "nq-radio-tone").start()
    }

    fun talkPermit() {
        val b = ShortArray(at(170))
        tone(b, at(0), 40, 910.0, 0.33)
        tone(b, at(60), 40, 910.0, 0.33)
        tone(b, at(120), 45, 910.0, 0.33)
        play(b)
    }

    fun squelchOpen() {
        val b = ShortArray(at(250))
        noise(b, 0, 45, 0.35, true)
        mdc(b, at(50), 190, 0.3, 7L)
        play(b)
    }

    fun rxEnd() {
        val b = ShortArray(at(330))
        mdc(b, 0, 190, 0.3, 11L)
        noise(b, at(200), 120, 0.4, true)
        play(b)
    }
}
