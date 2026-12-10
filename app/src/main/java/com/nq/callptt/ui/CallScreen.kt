package com.nq.callptt.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nq.callptt.MainViewModel
import com.nq.callptt.comm.CallState

@Composable
fun CallScreen(state: CallState, vm: MainViewModel) {
    val now = rememberNow()
    BackHandler { /* keep the call screen in front while a call is in progress */ }

    val peer = when (state) {
        is CallState.Outgoing -> state.peer
        is CallState.Incoming -> state.peer
        is CallState.Active -> state.peer
        CallState.Idle -> return
    }
    val status = when (state) {
        is CallState.Outgoing -> "جاري الاتصال…"
        is CallState.Incoming -> "مكالمة واردة"
        is CallState.Active -> formatDuration((now - state.connectedAt) / 1000)
        CallState.Idle -> ""
    }

    Box(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(NQColors.DarkTeal, NQColors.Teal)))
    ) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(72.dp))
            Avatar(peer.initials, 120.dp, bg = Color.White.copy(alpha = 0.18f), fg = Color.White)
            Spacer(Modifier.height(20.dp))
            Text(peer.name, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("${peer.department} • ${peer.deviceName}", color = Color.White.copy(alpha = 0.8f))
            Text(peer.addressLabel, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
            Spacer(Modifier.height(16.dp))
            Text(status, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))

            when (state) {
                is CallState.Incoming -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        CircleAction(Icons.Filled.CallEnd, "رفض", NQColors.Red, vm::reject)
                        CircleAction(Icons.Filled.Voicemail, "مشغول", NQColors.Amber, vm::declineBusy)
                        CircleAction(Icons.Filled.Call, "رد", NQColors.Green, vm::accept)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "زرار الصوت الجانبي = مشغول (يسيبلك رسالة وهتكلمه بعدين)",
                        color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp
                    )
                }
                is CallState.Outgoing -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    CircleAction(Icons.Filled.CallEnd, "إنهاء", NQColors.Red, vm::hangup)
                }
                is CallState.Active -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    CircleAction(
                        if (state.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        if (state.muted) "إلغاء الكتم" else "كتم",
                        if (state.muted) Color.White else Color.White.copy(alpha = 0.2f),
                        vm::toggleMute, iconTint = if (state.muted) NQColors.DarkTeal else Color.White
                    )
                    CircleAction(Icons.Filled.CallEnd, "إنهاء", NQColors.Red, vm::hangup)
                    CircleAction(
                        Icons.AutoMirrored.Filled.VolumeUp, "مكبر الصوت",
                        if (state.speaker) Color.White else Color.White.copy(alpha = 0.2f),
                        vm::toggleSpeaker, iconTint = if (state.speaker) NQColors.DarkTeal else Color.White
                    )
                }
                CallState.Idle -> Unit
            }
            Spacer(Modifier.height(48.dp))
        }
    }
}

@Composable
private fun CircleAction(icon: ImageVector, label: String, bg: Color, onClick: () -> Unit, iconTint: Color = Color.White) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            IconButton(onClick = onClick, modifier = Modifier.size(72.dp)) {
                Icon(icon, label, tint = iconTint, modifier = Modifier.size(32.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = Color.White, fontSize = 13.sp)
    }
}
