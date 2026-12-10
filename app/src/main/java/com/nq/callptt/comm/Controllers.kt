package com.nq.callptt.comm

import com.nq.callptt.audio.AudioCapture
import com.nq.callptt.audio.AudioPacket
import com.nq.callptt.audio.AudioPlayer
import com.nq.callptt.audio.JitterBuffer
import com.nq.callptt.data.CallDirection
import com.nq.callptt.net.ControlMessage
import com.nq.callptt.net.MsgType
import com.nq.callptt.net.Peer
import com.nq.callptt.net.Via
import com.nq.callptt.service.Notifications
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

private fun now() = System.currentTimeMillis()

// ====================================================================== Calls

sealed interface CallState {
    data object Idle : CallState
    data class Outgoing(val peer: Peer, val callId: String, val startedAt: Long) : CallState
    data class Incoming(val peer: Peer, val callId: String, val startedAt: Long) : CallState
    data class Active(
        val peer: Peer,
        val callId: String,
        val connectedAt: Long,
        val muted: Boolean,
        val speaker: Boolean,
        val outgoing: Boolean
    ) : CallState
}

/** Full-duplex 1:1 call over UDP with simple reliable signaling (retries + call id). */
class CallController(private val e: CommEngine) {
    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val lock = Any()
    private var inviteJob: Job? = null
    private var ringJob: Job? = null
    private var watchdog: Job? = null
    private var capture: AudioCapture? = null
    private var player: AudioPlayer? = null
    @Volatile private var jitter: JitterBuffer? = null
    @Volatile private var activeStream = 0
    @Volatile private var lastRx = 0L
    @Volatile private var seq = 0

    val isBusy: Boolean get() = _state.value !is CallState.Idle

    fun startCall(peer: Peer): Boolean {
        synchronized(lock) {
            if (isBusy) { e.toast("توجد مكالمة جارية بالفعل"); return false }
            if (e.ptt.isActive()) { e.toast("أنهِ محادثة اللاسلكي أولاً"); return false }
            if (!peer.online) { e.toast("${peer.name} غير متصل حالياً"); return false }
            val cid = UUID.randomUUID().toString()
            val started = now()
            _state.value = CallState.Outgoing(peer, cid, started)
            e.tones.startRingback()
            inviteJob = e.scope.launch {
                repeat(INVITE_ATTEMPTS) {
                    if (!isOutgoing(cid)) return@launch
                    e.sendTo(peer, MsgType.INVITE, callId = cid)
                    delay(1000)
                }
                synchronized(lock) {
                    if (isOutgoing(cid)) {
                        e.sendTo(peer, MsgType.END, callId = cid)
                        e.toast("لم يتم الرد")
                        finish(peer, CallDirection.OUT_NO_ANSWER, started, 0)
                    }
                }
            }
            return true
        }
    }

    private fun isOutgoing(cid: String): Boolean = (_state.value as? CallState.Outgoing)?.callId == cid

    fun onMessage(m: ControlMessage, from: Peer) {
        val cid = m.callId ?: return
        synchronized(lock) {
            val cur = _state.value
            when (m.type) {
                MsgType.INVITE -> when {
                    cur is CallState.Incoming && cur.callId == cid -> Unit
                    cur is CallState.Active && cur.callId == cid -> e.sendTo(from, MsgType.ACCEPT, callId = cid)
                    cur !is CallState.Idle || e.ptt.isTransmitting() || e.router.inExternalCall() ->
                        replyUnavailable(from, cid)
                    else -> onIncoming(from, cid)
                }
                MsgType.ACCEPT -> if (cur is CallState.Outgoing && cur.callId == cid) {
                    inviteJob?.cancel()
                    e.tones.stopRingback()
                    goActive(from, cid, outgoing = true)
                }
                MsgType.REJECT, MsgType.BUSY -> if (cur is CallState.Outgoing && cur.callId == cid) {
                    val busy = m.type == MsgType.BUSY
                    val note = m.text?.takeIf { it.isNotBlank() }
                    if (busy && m.channel == VM_SUPPORTED) {
                        // They are on another call: offer to leave a voice message
                        e.voicemail.offer(from, note)
                    } else if (busy && note != null) {
                        // Auto text from the other side ("غير متاح") — show it as a message, not just a toast.
                        Notifications.showAlert(e.context, cur.peer.name, note)
                        e.tones.alert()
                    }
                    e.toast(
                        when {
                            busy && note != null -> "${cur.peer.name}: $note"
                            busy -> "${cur.peer.name} مشغول حالياً"
                            else -> "تم رفض المكالمة"
                        }
                    )
                    finish(cur.peer, if (busy) CallDirection.OUT_BUSY else CallDirection.OUT_REJECTED, cur.startedAt, 0)
                }
                MsgType.END -> when {
                    cur is CallState.Incoming && cur.callId == cid -> {
                        e.toast("مكالمة فائتة من ${cur.peer.name}")
                        finish(cur.peer, CallDirection.MISSED, cur.startedAt, 0)
                    }
                    cur is CallState.Active && cur.callId == cid -> {
                        e.toast("انتهت المكالمة")
                        finishActive(cur)
                    }
                    cur is CallState.Outgoing && cur.callId == cid ->
                        finish(cur.peer, CallDirection.OUT_NO_ANSWER, cur.startedAt, 0)
                    else -> Unit
                }
                else -> Unit
            }
        }
    }

    /** Callers retry INVITE every second — remember which call ids already got the auto text. */
    private val unavailableReplied = LinkedHashSet<String>()

    /**
     * We're already busy (app call, PTT, or a normal phone / WhatsApp call): answer BUSY carrying the
     * "غير متاح" text so the caller sees it as a message, and tell this user who tried to reach them.
     */
    private fun replyUnavailable(from: Peer, cid: String) {
        // channel = "VM" tells the caller it can leave a voice message
        e.sendTo(from, MsgType.BUSY, callId = cid, channel = VM_SUPPORTED, text = UNAVAILABLE_TEXT)
        if (unavailableReplied.add(cid)) {
            if (unavailableReplied.size > 50) unavailableReplied.remove(unavailableReplied.first())
            Notifications.showAlert(e.context, from.name, "حاول الاتصال بك أثناء مكالمتك — يقدر يسيبلك رسالة صوتية")
            e.logCall(from, CallDirection.MISSED, now(), 0)
        }
    }

    private fun onIncoming(peer: Peer, cid: String) {
        e.voicemail.pause()   // a call is ringing: hold the voice message where it is
        e.ptt.stopAll()
        val started = now()
        _state.value = CallState.Incoming(peer, cid, started)
        e.tones.startRinging()
        Notifications.showIncomingCall(e.context, peer)
        ringJob = e.scope.launch {
            delay(RING_TIMEOUT_MS)
            synchronized(lock) {
                val c = _state.value
                if (c is CallState.Incoming && c.callId == cid) {
                    e.toast("مكالمة فائتة من ${c.peer.name}")
                    finish(c.peer, CallDirection.MISSED, c.startedAt, 0)
                }
            }
        }
    }

    fun accept() {
        synchronized(lock) {
            val c = _state.value as? CallState.Incoming ?: return
            ringJob?.cancel()
            e.tones.stopRinging()
            Notifications.cancelCall(e.context)
            e.scope.launch { repeat(3) { e.sendTo(c.peer, MsgType.ACCEPT, callId = c.callId); delay(150) } }
            goActive(c.peer, c.callId, outgoing = false)
        }
    }

    fun reject() {
        synchronized(lock) {
            val c = _state.value as? CallState.Incoming ?: return
            e.scope.launch { repeat(2) { e.sendTo(c.peer, MsgType.REJECT, callId = c.callId); delay(150) } }
            finish(c.peer, CallDirection.REJECTED, c.startedAt, 0)
        }
    }

    /**
     * "مشغول" — decline the ringing call but let the caller leave a voice message (saved here),
     * and tell them we'll call back. Triggered by the side volume key or the button on the call screen.
     */
    fun declineBusy() {
        synchronized(lock) {
            val c = _state.value as? CallState.Incoming ?: return
            e.scope.launch {
                repeat(2) {
                    e.sendTo(c.peer, MsgType.BUSY, callId = c.callId, channel = VM_SUPPORTED, text = BUSY_LATER_TEXT)
                    delay(150)
                }
            }
            e.toast("تم إبلاغ ${c.peer.name}: $BUSY_LATER_TEXT")
            finish(c.peer, CallDirection.REJECTED, c.startedAt, 0)
        }
    }

    fun hangup() {
        synchronized(lock) {
            when (val c = _state.value) {
                CallState.Idle -> Unit
                is CallState.Outgoing -> {
                    e.sendTo(c.peer, MsgType.END, callId = c.callId)
                    finish(c.peer, CallDirection.OUT_CANCELLED, c.startedAt, 0)
                }
                is CallState.Incoming -> reject()
                is CallState.Active -> {
                    e.scope.launch { repeat(3) { e.sendTo(c.peer, MsgType.END, callId = c.callId); delay(150) } }
                    finishActive(c)
                }
            }
        }
    }

    fun toggleMute() {
        synchronized(lock) {
            val c = _state.value as? CallState.Active ?: return
            val m = !c.muted
            capture?.muted = m
            _state.value = c.copy(muted = m)
        }
    }

    fun toggleSpeaker() {
        synchronized(lock) {
            val c = _state.value as? CallState.Active ?: return
            val s = !c.speaker
            e.router.setSpeaker(s)
            _state.value = c.copy(speaker = s)
        }
    }

    private fun goActive(peer: Peer, cid: String, outgoing: Boolean) {
        val internet = peer.via == Via.SERVER
        val jb = if (internet) JitterBuffer(prebufferFrames = 6, maxFrames = 25) else JitterBuffer(prebufferFrames = 3, maxFrames = 10)
        jitter = jb
        activeStream = cid.hashCode()
        lastRx = now()
        seq = 0
        e.router.enterCall(speaker = false)
        player = AudioPlayer(jb, forCall = true).also { it.start() }
        val sink = e.audioSink(listOf(peer))
        val stream = activeStream
        capture = AudioCapture(e.context) { frame ->
            sink(AudioPacket.build(AudioPacket.KIND_CALL, stream, seq++, frame))
        }.also { if (!it.start()) e.toast("لا توجد صلاحية للميكروفون") }
        _state.value = CallState.Active(peer, cid, now(), muted = false, speaker = false, outgoing = outgoing)

        watchdog = e.scope.launch {
            while (isActive) {
                delay(1000)
                if (now() - lastRx > MEDIA_TIMEOUT_MS) {
                    synchronized(lock) {
                        val c = _state.value
                        if (c is CallState.Active && c.callId == cid) {
                            e.toast("انقطع الاتصال بـ ${peer.name}")
                            finishActive(c)
                        }
                    }
                    break
                }
            }
        }
    }

    fun onAudio(p: AudioPacket.Parsed) {
        if (p.kind != AudioPacket.KIND_CALL || p.stream != activeStream || activeStream == 0) return
        jitter?.put(p.seq, p.pcm)
        lastRx = now()
    }

    private fun finishActive(c: CallState.Active) {
        val dur = ((now() - c.connectedAt) / 1000).toInt()
        finish(c.peer, if (c.outgoing) CallDirection.OUT else CallDirection.IN, c.connectedAt, dur)
    }

    private fun finish(peer: Peer, dir: CallDirection, startedAt: Long, dur: Int) {
        inviteJob?.cancel(); ringJob?.cancel(); watchdog?.cancel()
        e.tones.stopRingback()
        e.tones.stopRinging()
        Notifications.cancelCall(e.context)
        activeStream = 0
        capture?.stop(); capture = null
        player?.stop(); player = null
        jitter = null
        e.router.exitCall()
        e.logCall(peer, dir, startedAt, dur)
        _state.value = CallState.Idle
    }

    companion object {
        const val INVITE_ATTEMPTS = 30
        const val RING_TIMEOUT_MS = 32_000L
        const val MEDIA_TIMEOUT_MS = 15_000L
        const val UNAVAILABLE_TEXT = "غير متاح حالياً — في مكالمة أخرى"
        const val VM_SUPPORTED = "VM"
        const val BUSY_LATER_TEXT = "مشغول حالياً — هكلمك بعد شوية"
    }
}

// ====================================================================== Push-To-Talk

sealed interface PttChannel {
    data object All : PttChannel
    data class Department(val name: String) : PttChannel
    data class Person(val peer: Peer) : PttChannel

    val label: String
        get() = when (this) {
            All -> "الكل"
            is Department -> "قسم $name"
            is Person -> peer.name
        }
    val code: String
        get() = when (this) {
            All -> "ALL"
            is Department -> "DEPT:$name"
            is Person -> "PEER:${peer.deviceId}"
        }
}

data class PttState(
    val channel: PttChannel = PttChannel.All,
    val transmitting: Boolean = false,
    val txStartedAt: Long = 0,
    val txTargets: Int = 0,
    val rxPeer: Peer? = null,
    val rxChannel: String? = null,
    val rxStartedAt: Long = 0
)

/** Half-duplex walkie-talkie: one talker per floor, unicast fan-out to channel members. */
class PttController(private val e: CommEngine) {
    private val _state = MutableStateFlow(PttState())
    val state: StateFlow<PttState> = _state.asStateFlow()

    private val lock = Any()
    private var capture: AudioCapture? = null
    private var txJob: Job? = null
    private var txTargets: List<Peer> = emptyList()
    private var txCid: String = ""
    @Volatile private var txSeq = 0

    @Volatile private var rxCid: String? = null
    @Volatile private var rxStream = 0
    @Volatile private var rxLast = 0L
    @Volatile private var jitter: JitterBuffer? = null
    private var player: AudioPlayer? = null
    private var rxWatch: Job? = null
    private var lastEndedCid: String? = null

    fun isTransmitting() = _state.value.transmitting
    fun isActive() = _state.value.transmitting || _state.value.rxPeer != null

    fun setChannel(ch: PttChannel) {
        synchronized(lock) {
            if (_state.value.transmitting) return
            _state.value = _state.value.copy(channel = ch)
        }
    }

    private fun targets(ch: PttChannel): List<Peer> {
        val online = e.peers.peers.value.filter { it.online }
        return when (ch) {
            PttChannel.All -> online
            is PttChannel.Department -> online.filter { it.department == ch.name }
            is PttChannel.Person -> online.filter { it.deviceId == ch.peer.deviceId }
        }
    }

    fun press(): Boolean {
        synchronized(lock) {
            val s = _state.value
            if (s.transmitting) return true
            if (e.calls.isBusy) { e.toast("لا يمكن استخدام اللاسلكي أثناء مكالمة"); return false }
            val speaker = s.rxPeer
            if (speaker != null) { e.toast("القناة مشغولة — ${speaker.name} يتحدث الآن"); return false }
            val t = targets(s.channel)
            if (t.isEmpty()) { e.toast("لا يوجد موظفون متصلون في هذه القناة"); return false }

            val cid = UUID.randomUUID().toString()
            txCid = cid; txTargets = t; txSeq = 0
            val chCode = s.channel.code
            e.scope.launch {
                repeat(2) {
                    t.forEach { e.sendTo(it, MsgType.PTT_START, callId = cid, channel = chCode) }
                    delay(80)
                }
            }
            val sink = e.audioSink(t)
            val stream = cid.hashCode()
            val cap = AudioCapture(e.context) { frame ->
                sink(AudioPacket.build(AudioPacket.KIND_PTT, stream, txSeq++, frame))
            }
            if (!cap.start()) { e.toast("لا توجد صلاحية للميكروفون"); return false }
            e.tones.pttStart()
            capture = cap
            _state.value = s.copy(transmitting = true, txStartedAt = now(), txTargets = t.size)
            txJob = e.scope.launch {
                delay(MAX_TALK_MS)
                e.toast("تم إيقاف الإرسال تلقائياً بعد دقيقة")
                release()
            }
            return true
        }
    }

    fun release() {
        synchronized(lock) {
            val s = _state.value
            if (!s.transmitting) return
            txJob?.cancel(); txJob = null
            capture?.stop(); capture = null
            val t = txTargets
            val cid = txCid
            e.scope.launch {
                repeat(2) {
                    t.forEach { e.sendTo(it, MsgType.PTT_END, callId = cid) }
                    delay(80)
                }
            }
            e.tones.pttEnd()
            val dur = ((now() - s.txStartedAt) / 1000).toInt()
            val target = (s.channel as? PttChannel.Person)?.peer
            e.logCall(target, CallDirection.PTT_OUT, s.txStartedAt, dur, nameOverride = "لاسلكي: ${s.channel.label}")
            _state.value = s.copy(transmitting = false, txStartedAt = 0, txTargets = 0)
        }
    }

    fun stopAll() {
        release()
        synchronized(lock) { if (rxCid != null) endRx() }
    }

    fun onMessage(m: ControlMessage, from: Peer) {
        val cid = m.callId ?: return
        synchronized(lock) {
            when (m.type) {
                MsgType.PTT_START -> {
                    val s = _state.value
                    if (e.calls.isBusy || s.transmitting) return
                    if (rxCid != null || cid == lastEndedCid) return
                    startRx(from, cid, m.channel)
                }
                MsgType.PTT_END -> if (cid == rxCid) endRx()
                else -> Unit
            }
        }
    }

    private fun startRx(peer: Peer, cid: String, channel: String?) {
        val jb = if (peer.via == Via.SERVER) JitterBuffer(prebufferFrames = 8, maxFrames = 40)
        else JitterBuffer(prebufferFrames = 4, maxFrames = 25)
        jitter = jb
        rxCid = cid
        rxStream = cid.hashCode()
        rxLast = now()
        e.tones.rxStart()
        player = AudioPlayer(jb, forCall = false).also { it.start() }
        _state.value = _state.value.copy(rxPeer = peer, rxChannel = channel, rxStartedAt = now())
        rxWatch = e.scope.launch {
            while (isActive) {
                delay(300)
                if (now() - rxLast > RX_SILENCE_TIMEOUT_MS) {
                    synchronized(lock) { if (rxCid == cid) endRx() }
                    break
                }
            }
        }
    }

    private fun endRx() {
        val s = _state.value
        rxWatch?.cancel(); rxWatch = null
        lastEndedCid = rxCid
        rxCid = null
        rxStream = 0
        player?.stop(); player = null
        jitter = null
        e.tones.rxEnd()
        s.rxPeer?.let {
            e.logCall(it, CallDirection.PTT_IN, s.rxStartedAt, ((now() - s.rxStartedAt) / 1000).toInt())
        }
        _state.value = s.copy(rxPeer = null, rxChannel = null, rxStartedAt = 0)
    }

    fun onAudio(p: AudioPacket.Parsed) {
        if (p.kind != AudioPacket.KIND_PTT || rxCid == null || p.stream != rxStream) return
        jitter?.put(p.seq, p.pcm)
        rxLast = now()
    }

    companion object {
        const val MAX_TALK_MS = 60_000L
        const val RX_SILENCE_TIMEOUT_MS = 2_000L
    }
}
