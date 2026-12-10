package com.nq.callptt.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nq.callptt.MainViewModel
import com.nq.callptt.comm.CallController
import com.nq.callptt.comm.Voicemail
import com.nq.callptt.comm.VmPlayback

/** Shown to the caller when the other person is on another call: hold to record a voice message. */
@Composable
fun VoicemailOfferDialog(vm: MainViewModel) {
    val s = vm.voicemailSend.collectAsStateWithLifecycle().value ?: return
    val haptics = LocalHapticFeedback.current
    val start by rememberUpdatedState(vm::vmRecordStart)
    val stop by rememberUpdatedState(vm::vmRecordStop)
    val now = rememberNow(500)
    val color by animateColorAsState(if (s.recording) NQColors.Red else NQColors.Teal, label = "vm")

    AlertDialog(
        onDismissRequest = { if (!s.recording) vm.vmDismiss() },
        title = {
            Text(
                when {
                    s.toSelf -> "رسالة صوتية تجريبية"
                    s.note != null && s.note != CallController.UNAVAILABLE_TEXT -> "${s.peer.name}: ${s.note}"
                    else -> "${s.peer.name} في مكالمة تانية"
                },
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (s.toSelf) "سجّل رسالة لنفسك عشان تتأكد إن التسجيل والحفظ والتشغيل شغالين."
                    else "سيب له رسالة صوتية وهتوصله يسمعها بعد ما يخلص.",
                    textAlign = TextAlign.Center, color = NQColors.Grey, fontSize = 13.sp
                )
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier.size(110.dp).clip(CircleShape).background(color)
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
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.Mic, null, tint = Color.White, modifier = Modifier.size(40.dp))
                        Text(
                            if (s.recording) formatDuration((now - s.startedAt) / 1000) else "اضغط واتكلم",
                            color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    if (s.recording) "سيب الزرار للإرسال" else "اضغط مع الاستمرار وسجّل (حد أقصى دقيقة)",
                    fontSize = 12.sp, color = if (s.recording) NQColors.Red else NQColors.TextDark
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { if (s.recording) vm.vmCancel() else vm.vmDismiss() }) {
                Text(if (s.recording) "إلغاء التسجيل" else "مش دلوقتي")
            }
        }
    )
}

/** "الرسائل الصوتية" block: play / pause / resume, seek bar, delete. */
fun LazyListScope.voicemailSection(list: List<Voicemail>, playback: VmPlayback?, vm: MainViewModel) {
    if (list.isEmpty()) return
    item {
        val unread = list.count { !it.heard }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("الرسائل الصوتية")
            if (unread > 0) {
                Spacer(Modifier.width(8.dp))
                Box(Modifier.clip(RoundedCornerShape(10.dp)).background(NQColors.Red).padding(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("$unread جديدة", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    items(list, key = { "vm_" + it.id }) { v ->
        val pb = playback?.takeIf { it.id == v.id }
        val isPlaying = pb != null && !pb.paused
        Card(
            colors = CardDefaults.cardColors(containerColor = if (v.heard) Color.White else NQColors.LightTeal),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp).fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Play ▶ / Pause ⏸ — pausing keeps the position, tapping again continues from there
                    Box(
                        Modifier.size(42.dp).clip(CircleShape).background(if (isPlaying) NQColors.Amber else NQColors.Teal),
                        contentAlignment = Alignment.Center
                    ) {
                        IconButton(onClick = { if (isPlaying) vm.vmPause() else vm.vmPlay(v) }) {
                            Icon(
                                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                if (isPlaying) "إيقاف مؤقت" else "تشغيل", tint = Color.White
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Voicemail, null, tint = NQColors.Teal, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(v.fromName.ifBlank { "—" }, fontWeight = if (v.heard) FontWeight.SemiBold else FontWeight.Bold, color = NQColors.TextDark)
                        }
                        Text(
                            if (pb != null) "${formatDuration(pb.posMs / 1000L)} / ${formatDuration(pb.durMs / 1000L)}" +
                                (if (pb.paused) " • متوقفة مؤقتاً" else "")
                            else "${formatDateTime(v.ts)} • ${formatDuration(v.durationSec.toLong())}",
                            color = if (pb?.paused == true) NQColors.Amber else NQColors.Grey, fontSize = 12.sp
                        )
                    }
                    if (!v.fromName.endsWith("(تجربة)") && v.fromDeviceId.isNotBlank()) {
                        IconButton(onClick = { vm.callById(v.fromDeviceId) }) { Icon(Icons.Filled.Call, "اتصل به", tint = NQColors.Green) }
                    }
                    if (pb != null) IconButton(onClick = vm::vmStop) { Icon(Icons.Filled.Stop, "إيقاف", tint = NQColors.Grey) }
                    IconButton(onClick = { vm.vmDelete(v) }) { Icon(Icons.Filled.Delete, "حذف", tint = NQColors.Grey) }
                }
                if (pb != null) {
                    Text("زرار الصوت الجانبي: إيقاف مؤقت / تكملة", color = NQColors.Grey, fontSize = 11.sp)
                    Slider(
                        value = pb.posMs.toFloat() / pb.durMs,
                        onValueChange = { vm.vmSeek(it) },
                        colors = SliderDefaults.colors(thumbColor = NQColors.Teal, activeTrackColor = NQColors.Teal),
                        modifier = Modifier.fillMaxWidth().height(28.dp)
                    )
                }
            }
        }
    }
}
