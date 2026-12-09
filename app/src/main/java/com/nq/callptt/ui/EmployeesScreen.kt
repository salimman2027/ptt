@file:OptIn(ExperimentalMaterial3Api::class)

package com.nq.callptt.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nq.callptt.MainViewModel
import com.nq.callptt.ProfileLoad
import com.nq.callptt.comm.ConnectionState
import com.nq.callptt.comm.PttChannel
import com.nq.callptt.comm.PttState
import com.nq.callptt.comm.ServerStatus
import com.nq.callptt.data.ProfileEntity
import com.nq.callptt.net.Peer

@Composable
fun EmployeesTab(vm: MainViewModel) {
    val profile = (vm.profile.collectAsStateWithLifecycle().value as? ProfileLoad.Ready)?.profile
    val conn by vm.connection.collectAsStateWithLifecycle()
    val filtered by vm.filteredPeers.collectAsStateWithLifecycle()
    val all by vm.peers.collectAsStateWithLifecycle()
    val depts by vm.departments.collectAsStateWithLifecycle()
    val search by vm.search.collectAsStateWithLifecycle()
    val dept by vm.deptFilter.collectAsStateWithLifecycle()
    val ptt by vm.ptt.collectAsStateWithLifecycle()
    val serverStatus by vm.serverStatus.collectAsStateWithLifecycle()
    val now = rememberNow()
    var alertTarget by remember { mutableStateOf<Peer?>(null) }

    Column(Modifier.fillMaxSize()) {
        // ---- Fixed header: search is always visible at the top, never scrolls away
        Column(
            Modifier.fillMaxWidth().background(Color.White).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp)
        ) {
            OutlinedTextField(
                value = search, onValueChange = { vm.search.value = it },
                leadingIcon = { Icon(Icons.Filled.Search, null, tint = NQColors.Teal) },
                trailingIcon = {
                    if (search.isNotEmpty()) IconButton(onClick = { vm.search.value = "" }) { Icon(Icons.Filled.Close, "مسح") }
                },
                placeholder = { Text("ابحث بالاسم أو الكود أو القسم") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                shape = RoundedCornerShape(26.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NQColors.Teal, unfocusedBorderColor = NQColors.Teal.copy(alpha = 0.5f),
                    focusedContainerColor = NQColors.LightTeal, unfocusedContainerColor = NQColors.LightTeal
                )
            )
            Spacer(Modifier.height(6.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                // One groups row: filters the list AND sets the walkie-talkie channel
                item { DeptChip("الكل", dept == null) { vm.deptFilter.value = null; vm.setPttChannel(PttChannel.All) } }
                items(depts) { d -> DeptChip(d, dept == d) { vm.deptFilter.value = d; vm.setPttChannel(PttChannel.Department(d)) } }
            }
            StatusStrip(profile, conn, serverStatus, all.count { it.online }, all.size)
        }
        HorizontalDivider(color = NQColors.Border)

        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Hide the PTT panel while searching so results come first
            if (search.isBlank()) item { PttPanel(ptt, dept, now, vm) }
            if (filtered.isEmpty()) {
                item { EmptyPeers(conn, searching = search.isNotBlank()) }
            }
            items(filtered, key = { it.deviceId }) { p ->
                EmployeeRow(
                    p, now,
                    onCall = { vm.call(p) },
                    onPtt = { vm.setPttChannel(PttChannel.Person(p)) },
                    onAlert = { alertTarget = p }
                )
            }
        }
    }

    alertTarget?.let { target ->
        var text by remember(target.deviceId) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { alertTarget = null },
            title = { Text("إرسال تنبيه إلى ${target.name}") },
            text = {
                OutlinedTextField(text, { text = it }, placeholder = { Text("مثال: من فضلك تواصل معي") }, modifier = Modifier.fillMaxWidth())
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.sendAlert(target, text.ifBlank { "تنبيه: ${profile?.name ?: ""} يطلبك" })
                    alertTarget = null
                }) { Text("إرسال") }
            },
            dismissButton = { TextButton(onClick = { alertTarget = null }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun DeptChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected, onClick = onClick, label = { Text(label, fontSize = 12.sp) },
        modifier = Modifier.height(30.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = NQColors.Teal, selectedLabelColor = Color.White
        )
    )
}

/** One slim line: who I am + LAN / internet status + online count (replaces the big profile card). */
@Composable
private fun StatusStrip(profile: ProfileEntity?, conn: ConnectionState, server: ServerStatus, online: Int, total: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val lanColor = when {
            !conn.running -> NQColors.Grey
            conn.wifi || conn.ip != null -> NQColors.Green
            else -> NQColors.Red
        }
        Dot(lanColor)
        Spacer(Modifier.width(4.dp))
        Text(
            "${profile?.name ?: ""} • ${profile?.code ?: ""}",
            color = NQColors.TextDark, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        when (server) {
            ServerStatus.Disabled -> Unit
            ServerStatus.Connecting -> NetTag("إنترنت…", NQColors.Amber)
            is ServerStatus.Connected -> NetTag("إنترنت", NQColors.Green)
            is ServerStatus.Error -> NetTag("إنترنت ✕", NQColors.Red)
        }
        Spacer(Modifier.width(8.dp))
        Text("متصل $online/$total", color = NQColors.Grey, fontSize = 12.sp)
    }
}

@Composable
private fun Dot(c: Color) = Box(Modifier.size(8.dp).clip(CircleShape).background(c))

@Composable
private fun NetTag(text: String, c: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Dot(c); Spacer(Modifier.width(3.dp)); Text(text, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Compact walkie-talkie bar: round button on one side, channel + status on the other. */
@Composable
private fun PttPanel(ptt: PttState, dept: String?, now: Long, vm: MainViewModel) {
    val haptics = LocalHapticFeedback.current
    val press by rememberUpdatedState(vm::pttPress)
    val release by rememberUpdatedState(vm::pttRelease)
    val rx = ptt.rxPeer
    val color by animateColorAsState(
        when {
            ptt.transmitting -> NQColors.Red
            rx != null -> NQColors.Amber
            else -> NQColors.Teal
        }, label = "ptt"
    )

    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.padding(10.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(color)
                    .pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            if (press()) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                tryAwaitRelease()
                                release()
                            }
                        })
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.Mic, "اضغط مع الاستمرار", tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                val status = when {
                    ptt.transmitting ->
                        "جاري الإرسال إلى ${ptt.channel.label} (${ptt.txTargets}) • ${formatDuration((now - ptt.txStartedAt) / 1000)}"
                    rx != null -> "${rx.name} يتحدث • ${formatDuration((now - ptt.rxStartedAt) / 1000)}"
                    else -> "لاسلكي • ${ptt.channel.label} — اضغط مع الاستمرار"
                }
                Text(
                    status, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
                    color = when { ptt.transmitting -> NQColors.Red; rx != null -> NQColors.Amber; else -> NQColors.DarkTeal }
                )
                val ch = ptt.channel
                if (ch is PttChannel.Person && !ptt.transmitting) {
                    // Talking to one person (picked from their row) — one tap returns to the group above
                    Spacer(Modifier.height(2.dp))
                    TextButton(
                        onClick = { vm.setPttChannel(dept?.let { PttChannel.Department(it) } ?: PttChannel.All) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) { Text("رجوع إلى ${dept ?: "الكل"}", fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun EmployeeRow(p: Peer, now: Long, onCall: () -> Unit, onPtt: () -> Unit, onAlert: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(12.dp)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Avatar(p.initials, 38.dp, online = p.online)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name, fontWeight = FontWeight.Bold, color = NQColors.TextDark, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${p.department} • ${lastSeenText(p.online, p.lastSeen, now)}",
                    color = if (p.online) NQColors.Green else NQColors.Grey, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onAlert, enabled = p.online, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Filled.NotificationsActive, "تنبيه", tint = if (p.online) NQColors.Amber else NQColors.Border, modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onPtt, enabled = p.online, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Filled.Mic, "لاسلكي", tint = if (p.online) NQColors.Teal else NQColors.Border, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(2.dp))
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(if (p.online) NQColors.Green else NQColors.Border),
                contentAlignment = Alignment.Center
            ) {
                IconButton(onClick = onCall, enabled = p.online) { Icon(Icons.Filled.Call, "اتصال", tint = Color.White, modifier = Modifier.size(18.dp)) }
            }
        }
    }
}

@Composable
private fun EmptyPeers(conn: ConnectionState, searching: Boolean) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Filled.WifiOff, null, tint = NQColors.Border, modifier = Modifier.size(56.dp))
        Spacer(Modifier.size(8.dp))
        Text(if (searching) "لا توجد نتائج للبحث" else "لا يوجد موظفون ظاهرون حالياً", fontWeight = FontWeight.Bold, color = NQColors.TextDark)
        if (!searching) Text(
            if (!conn.running) "الخدمة متوقفة — شغّلها من الإعدادات"
            else "تأكد أن الأجهزة على نفس شبكة Wi-Fi، أو أضف عنوان IP يدوياً من الإعدادات",
            color = NQColors.Grey, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall
        )
    }
}
