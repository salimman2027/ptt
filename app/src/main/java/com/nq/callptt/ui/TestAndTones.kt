package com.nq.callptt.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nq.callptt.MainViewModel
import com.nq.callptt.audio.ToneOption
import com.nq.callptt.audio.ToneSettings
import com.nq.callptt.comm.ConnectionState
import com.nq.callptt.comm.ServerStatus

/** "التجربة والاختبار": test mic, speaker, radio tones and the "غير متاح" message — alone. */
@Composable
fun SelfTestCard(vm: MainViewModel, conn: ConnectionState, server: ServerStatus) {
    val st by vm.selfTest.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val start by rememberUpdatedState(vm::testRecordStart)
    val stop by rememberUpdatedState(vm::testRecordStop)

    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    val micOk = granted(Manifest.permission.RECORD_AUDIO)
    val notifOk = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    SettingsCard("التجربة والاختبار (بدون أي حد تاني)") {
        // ---- quick checklist
        CheckRow("صلاحية الميكروفون", micOk)
        CheckRow("صلاحية الإشعارات", notifOk)
        CheckRow("الخدمة شغالة", conn.running)
        CheckRow("الشبكة المحلية ${conn.ip?.let { "($it)" } ?: ""}", conn.ip != null)
        when (server) {
            ServerStatus.Disabled -> CheckRow("سيرفر الإنترنت: غير مفعّل", null)
            ServerStatus.Connecting -> CheckRow("سيرفر الإنترنت: جاري الاتصال…", null)
            is ServerStatus.Connected -> CheckRow("سيرفر الإنترنت: متصل", true)
            is ServerStatus.Error -> CheckRow("سيرفر الإنترنت: غير متصل", false)
        }
        CheckRow("موظفين ظاهرين الآن: ${vm.onlineCount}", null)

        Spacer(Modifier.height(12.dp))
        Text("تجربة الصوت (صدى)", fontWeight = FontWeight.Bold, color = NQColors.DarkTeal)
        Text(
            "اضغط مع الاستمرار واتكلم، وسيب الزرار — هتسمع صوتك راجع بنفس طريقة اللاسلكي بالظبط (النغمات + فلتر الراديو).",
            color = NQColors.Grey, fontSize = 12.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val color by animateColorAsState(
                when { st.recording -> NQColors.Red; st.playing -> NQColors.Amber; else -> NQColors.Teal }, label = "test"
            )
            Box(
                Modifier.size(72.dp).clip(CircleShape).background(color)
                    .pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            if (start()) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                tryAwaitRelease()
                                stop()
                            }
                        })
                    },
                contentAlignment = Alignment.Center
            ) { Icon(if (st.playing) Icons.Filled.VolumeUp else Icons.Filled.Mic, null, tint = Color.White, modifier = Modifier.size(32.dp)) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        st.recording -> "بيسجّل… ${st.seconds} ث"
                        st.playing -> "بيشغّل صوتك…"
                        st.heardVoice == true -> "الميكروفون والسماعة شغالين ✓"
                        st.heardVoice == false -> "الميكروفون ما سمعش صوت — اتكلم أعلى أو راجع الصلاحية"
                        else -> "اضغط مع الاستمرار"
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                    color = when (st.heardVoice) { false -> NQColors.Red; true -> NQColors.Green; else -> NQColors.TextDark }
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { if (st.recording) st.level else 0f },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = NQColors.Green, trackColor = NQColors.LightTeal
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = vm::testRadioTones, modifier = Modifier.weight(1f)) { Text("نغمات اللاسلكي", fontSize = 12.sp) }
            OutlinedButton(onClick = vm::previewRing, modifier = Modifier.weight(1f)) { Text("رنة المكالمة", fontSize = 12.sp) }
        }
        OutlinedButton(onClick = vm::testUnavailable, modifier = Modifier.fillMaxWidth()) {
            Text("شكل رسالة \"غير متاح\" عند المتصل", fontSize = 12.sp)
        }
    }
}

@Composable
private fun CheckRow(text: String, ok: Boolean?) {
    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        when (ok) {
            true -> Icon(Icons.Filled.CheckCircle, null, tint = NQColors.Green, modifier = Modifier.size(18.dp))
            false -> Icon(Icons.Filled.Error, null, tint = NQColors.Red, modifier = Modifier.size(18.dp))
            null -> Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(NQColors.Grey))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(text, fontSize = 13.sp, color = NQColors.TextDark)
    }
}

/** "النغمات": choose the call ringtone (built-in or from the phone), PTT tone style and alert tone. */
@Composable
fun TonesCard(vm: MainViewModel) {
    val ring by vm.ringChoice.collectAsStateWithLifecycle()
    val ptt by vm.pttChoice.collectAsStateWithLifecycle()
    val alert by vm.alertChoice.collectAsStateWithLifecycle()
    val customName by vm.customRingName.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        @Suppress("DEPRECATION")
        val uri: Uri? = res.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        if (uri != null) {
            val name = try { RingtoneManager.getRingtone(ctx, uri)?.getTitle(ctx) } catch (_: Exception) { null } ?: "نغمة من الجهاز"
            vm.setCustomRing(uri.toString(), name)
        }
    }
    fun openPicker() {
        picker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "اختر نغمة الاتصال")
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        })
    }

    SettingsCard("النغمات") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("نغمة المكالمة الواردة", fontWeight = FontWeight.Bold, color = NQColors.DarkTeal, modifier = Modifier.weight(1f))
            IconButton(onClick = vm::stopTonePreview) { Icon(Icons.Filled.Stop, "إيقاف", tint = NQColors.Grey) }
        }
        ToneSettings.RINGS.forEach { o ->
            val label = if (o.id == ToneSettings.RING_CUSTOM && customName != null) "من الجهاز: $customName" else o.label
            ToneRow(o.copy(label = label), selected = ring == o.id) {
                if (o.id == ToneSettings.RING_CUSTOM) openPicker() else vm.setRing(o.id)
            }
        }
        if (ring == ToneSettings.RING_CUSTOM) {
            OutlinedButton(onClick = { openPicker() }) { Text("تغيير نغمة الجهاز", fontSize = 12.sp) }
        }

        Spacer(Modifier.height(10.dp))
        Text("نغمة اللاسلكي", fontWeight = FontWeight.Bold, color = NQColors.DarkTeal)
        ToneSettings.PTTS.forEach { o -> ToneRow(o, ptt == o.id) { vm.setPttTone(o.id) } }

        Spacer(Modifier.height(10.dp))
        Text("نغمة التنبيهات والرسائل", fontWeight = FontWeight.Bold, color = NQColors.DarkTeal)
        ToneSettings.ALERTS.forEach { o -> ToneRow(o, alert == o.id) { vm.setAlertTone(o.id) } }

        Text("اختيار أي نغمة بيشغّلها لك عشان تسمعها.", color = NQColors.Grey, fontSize = 11.sp)
    }
}

@Composable
private fun ToneRow(o: ToneOption, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 0.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(o.label, fontSize = 14.sp, color = NQColors.TextDark, modifier = Modifier.weight(1f))
        Icon(Icons.Filled.PlayArrow, null, tint = if (selected) NQColors.Teal else NQColors.Border, modifier = Modifier.size(18.dp))
    }
}
