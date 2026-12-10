package com.nq.callptt

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nq.callptt.comm.CallState
import com.nq.callptt.comm.ConnectionState
import com.nq.callptt.comm.PttChannel
import com.nq.callptt.comm.PttState
import com.nq.callptt.comm.SelfTestState
import com.nq.callptt.comm.ServerStatus
import com.nq.callptt.audio.ToneSettings
import com.nq.callptt.data.ServerConfigEntity
import com.nq.callptt.data.CallLogEntity
import com.nq.callptt.data.ManualPeerEntity
import com.nq.callptt.data.ProfileEntity
import com.nq.callptt.net.Peer
import com.nq.callptt.service.CommService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface ProfileLoad {
    data object Loading : ProfileLoad
    data object Missing : ProfileLoad
    data class Ready(val profile: ProfileEntity) : ProfileLoad
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = AppGraph.engine
    private val repo = AppGraph.profileRepo
    private val db = AppGraph.db

    val profile: StateFlow<ProfileLoad> = repo.profile
        .map { if (it == null) ProfileLoad.Missing else ProfileLoad.Ready(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ProfileLoad.Loading)

    val connection: StateFlow<ConnectionState> = engine.connection
    val peers: StateFlow<List<Peer>> = engine.peers.peers
    val callState: StateFlow<CallState> = engine.calls.state
    val ptt: StateFlow<PttState> = engine.ptt.state
    val events: SharedFlow<String> = engine.events

    val history: StateFlow<List<CallLogEntity>> = db.callLogDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val manualPeers: StateFlow<List<ManualPeerEntity>> = db.manualPeerDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val serverStatus: StateFlow<ServerStatus> = engine.server.status
    val serverConfig: StateFlow<ServerConfigEntity?> = engine.serverConfig
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val search = MutableStateFlow("")
    val deptFilter = MutableStateFlow<String?>(null)

    val departments: StateFlow<List<String>> = peers
        .map { list -> list.map { it.department }.filter { it.isNotBlank() }.distinct().sorted() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val filteredPeers: StateFlow<List<Peer>> = combine(peers, search, deptFilter) { list, q, d ->
        val query = q.trim()
        list.filter { p ->
            (d == null || p.department == d) &&
                (query.isEmpty() || p.name.contains(query, true) || p.code.contains(query, true) ||
                    p.department.contains(query, true) || p.deviceName.contains(query, true) || p.ip.contains(query))
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // ---- profile & admin
    fun saveProfile(name: String, code: String, dept: String, device: String) {
        viewModelScope.launch {
            repo.save(name, code, dept, device)
            if (engine.connection.value.running) engine.refresh() else goOnline()
        }
    }

    suspend fun verifyPin(pin: String): Boolean = repo.verifyAdminPin(pin)
    fun setPin(pin: String) { viewModelScope.launch { repo.setAdminPin(pin) } }

    // ---- service
    fun goOnline() = CommService.start(getApplication<Application>())
    fun goOffline() = CommService.stop(getApplication<Application>())
    fun refresh() = engine.refresh()

    // ---- calls
    fun call(peer: Peer) { engine.calls.startCall(peer) }
    fun callById(id: String) {
        val p = engine.peers.get(id)
        if (p == null) engine.toast("الموظف غير موجود على الشبكة حالياً") else call(p)
    }
    fun accept() = engine.calls.accept()
    fun reject() = engine.calls.reject()
    fun declineBusy() = engine.calls.declineBusy()
    fun hangup() = engine.calls.hangup()
    fun toggleMute() = engine.calls.toggleMute()
    fun toggleSpeaker() = engine.calls.toggleSpeaker()

    // ---- PTT
    fun setPttChannel(ch: PttChannel) = engine.ptt.setChannel(ch)
    fun pttPress(): Boolean = engine.ptt.press()
    fun pttRelease() = engine.ptt.release()

    // ---- internet mode
    fun saveServerConfig(url: String, code: String, pin: String, enabled: Boolean) {
        engine.saveServerConfig(ServerConfigEntity(url = url.trim(), employeeCode = code.trim(), pin = pin, enabled = enabled))
        if (enabled && !engine.connection.value.running) goOnline()
    }

    // ---- misc
    fun sendAlert(peer: Peer, text: String) = engine.sendAlert(peer, text)
    fun addManualPeer(ip: String): Boolean = engine.addManualPeer(ip)
    fun removeManualPeer(ip: String) = engine.removeManualPeer(ip)
    fun clearHistory() { viewModelScope.launch { db.callLogDao().clear() } }

    // ---- voice messages
    val voicemails: StateFlow<List<com.nq.callptt.comm.Voicemail>> = engine.voicemail.list
    val voicemailSend: StateFlow<com.nq.callptt.comm.VoicemailSend?> = engine.voicemail.send
    val voicemailPlayback: StateFlow<com.nq.callptt.comm.VmPlayback?> = engine.voicemail.playback
    fun vmRecordStart(): Boolean = engine.voicemail.startRecording()
    fun vmRecordStop() = engine.voicemail.stopAndSend()
    fun vmDismiss() = engine.voicemail.dismissOffer()
    fun vmSelfTest() = engine.voicemail.offerSelfTest()
    fun vmCancel() = engine.voicemail.cancelRecording()
    fun vmPlay(v: com.nq.callptt.comm.Voicemail) = engine.voicemail.play(v)
    fun vmStop() = engine.voicemail.stopPlayback()
    fun vmPause() = engine.voicemail.pause()
    /** Returns true if a voice message was open and the key was used to pause/continue it. */
    fun vmToggleByKey(): Boolean = engine.voicemail.toggle()
    fun vmSeek(f: Float) = engine.voicemail.seek(f)
    fun vmDelete(v: com.nq.callptt.comm.Voicemail) = engine.voicemail.delete(v)

    // ---- self test (works with nobody else online)
    val selfTest: StateFlow<SelfTestState> = engine.selfTest.state
    fun testRecordStart(): Boolean = engine.selfTest.startRecording()
    fun testRecordStop() = engine.selfTest.stopAndPlay()
    fun testCancel() = engine.selfTest.cancel()
    fun testUnavailable() = engine.selfTest.previewUnavailable()
    val myIp: String? get() = engine.connection.value.ip
    val onlineCount: Int get() = engine.peers.peers.value.count { it.online }

    // ---- tones
    private val toneSettings get() = engine.tones.settings
    val ringChoice = MutableStateFlow(toneSettings.ring)
    val pttChoice = MutableStateFlow(toneSettings.ptt)
    val alertChoice = MutableStateFlow(toneSettings.alert)
    val customRingName = MutableStateFlow(toneSettings.customRingName)

    fun setRing(id: String) { toneSettings.ring = id; ringChoice.value = id; engine.tones.previewRing(id) }
    fun setCustomRing(uri: String, name: String) {
        toneSettings.customRingUri = uri; toneSettings.customRingName = name
        customRingName.value = name
        setRing(ToneSettings.RING_CUSTOM)
    }
    fun setPttTone(id: String) { toneSettings.ptt = id; pttChoice.value = id; engine.tones.previewPtt(id) }
    fun setAlertTone(id: String) { toneSettings.alert = id; alertChoice.value = id; engine.tones.previewAlert(id) }
    fun previewRing() = engine.tones.previewRing(toneSettings.ring)
    fun stopTonePreview() = engine.tones.stopPreview()
    fun testRadioTones() {
        viewModelScope.launch {
            engine.tones.pttStart(); kotlinx.coroutines.delay(700)
            engine.tones.rxStart(); kotlinx.coroutines.delay(900)
            engine.tones.rxEnd()
        }
    }
}
