package com.nq.callptt.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallMissedOutgoing
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nq.callptt.MainViewModel
import com.nq.callptt.ProfileLoad
import com.nq.callptt.comm.CommEngine
import com.nq.callptt.comm.ServerStatus
import com.nq.callptt.data.CallDirection
import com.nq.callptt.data.CallLogEntity
import com.nq.callptt.net.Ports
import kotlinx.coroutines.launch

// ====================================================================== History

private data class DirUi(val icon: ImageVector, val color: Color, val label: String)

private fun dirUi(d: String): DirUi = when (runCatching { CallDirection.valueOf(d) }.getOrNull()) {
    CallDirection.IN -> DirUi(Icons.AutoMirrored.Filled.CallReceived, NQColors.Green, "مكالمة واردة")
    CallDirection.OUT -> DirUi(Icons.AutoMirrored.Filled.CallMade, NQColors.Teal, "مكالمة صادرة")
    CallDirection.MISSED -> DirUi(Icons.AutoMirrored.Filled.CallMissed, NQColors.Red, "مكالمة فائتة")
    CallDirection.REJECTED -> DirUi(Icons.Filled.CallEnd, NQColors.Red, "مكالمة مرفوضة")
    CallDirection.OUT_NO_ANSWER -> DirUi(Icons.AutoMirrored.Filled.CallMissedOutgoing, NQColors.Amber, "لم يتم الرد")
    CallDirection.OUT_REJECTED -> DirUi(Icons.AutoMirrored.Filled.CallMissedOutgoing, NQColors.Red, "رفض الطرف الآخر")
    CallDirection.OUT_BUSY -> DirUi(Icons.AutoMirrored.Filled.CallMissedOutgoing, NQColors.Amber, "الطرف الآخر مشغول")
    CallDirection.OUT_CANCELLED -> DirUi(Icons.AutoMirrored.Filled.CallMissedOutgoing, NQColors.Grey, "تم الإلغاء")
    CallDirection.PTT_IN -> DirUi(Icons.Filled.RecordVoiceOver, NQColors.Amber, "لاسلكي وارد")
    CallDirection.PTT_OUT -> DirUi(Icons.Filled.Mic, NQColors.Teal, "لاسلكي صادر")
    null -> DirUi(Icons.Filled.History, NQColors.Grey, d)
}

@Composable
fun HistoryTab(vm: MainViewModel) {
    val logs by vm.history.collectAsStateWithLifecycle()
    val vms by vm.voicemails.collectAsStateWithLifecycle()
    val playingVm by vm.voicemailPlayback.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    val unread = vms.count { !it.heard }
    var page by rememberSaveable { mutableIntStateOf(if (unread > 0) 1 else 0) }

    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = page, containerColor = Color.White, contentColor = NQColors.DarkTeal) {
            Tab(page == 0, { page = 0 }, text = { Text("المكالمات واللاسلكي") })
            Tab(page == 1, { page = 1 }, text = {
                Text(if (unread > 0) "الرسائل الصوتية ($unread)" else "الرسائل الصوتية",
                    color = if (unread > 0) NQColors.Red else Color.Unspecified)
            })
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            if (page == 1) {
                voicemailSection(vms, playingVm, vm)
                if (vms.isEmpty()) item {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("مفيش رسايل صوتية لسه", fontWeight = FontWeight.Bold, color = NQColors.TextDark)
                        Text(
                            "لما حد يتصل بيك وانت في مكالمة، يقدر يسيبلك رسالة وهتظهر هنا.",
                            color = NQColors.Grey, fontSize = 12.sp
                        )
                    }
                }
                item {
                    OutlinedButton(onClick = vm::vmSelfTest, modifier = Modifier.fillMaxWidth()) {
                        Text("سجّل رسالة تجريبية لنفسك")
                    }
                }
            } else {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("سجل المكالمات واللاسلكي")
                        Spacer(Modifier.weight(1f))
                        if (logs.isNotEmpty()) IconButton(onClick = { confirmClear = true }) {
                            Icon(Icons.Filled.DeleteSweep, "مسح السجل", tint = NQColors.Red)
                        }
                    }
                }
                if (logs.isEmpty()) item {
                    Text("لا يوجد سجل بعد", color = NQColors.Grey, modifier = Modifier.padding(24.dp))
                }
                items(logs, key = { it.id }) { HistoryRow(it, onCall = { vm.callById(it.peerDeviceId) }) }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("مسح السجل") },
            text = { Text("سيتم حذف جميع سجلات المكالمات واللاسلكي من هذا الجهاز.") },
            confirmButton = { TextButton(onClick = { vm.clearHistory(); confirmClear = false }) { Text("مسح", color = NQColors.Red) } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun HistoryRow(log: CallLogEntity, onCall: () -> Unit) {
    val ui = dirUi(log.direction)
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(14.dp)) {
        // Tap anywhere on the entry to call that person back
        Row(
            Modifier.fillMaxWidth()
                .then(if (log.peerDeviceId.isNotBlank()) Modifier.clickable(onClick = onCall) else Modifier)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(ui.icon, null, tint = ui.color)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(log.peerName.ifBlank { "—" }, fontWeight = FontWeight.Bold, color = NQColors.TextDark)
                val dept = if (log.peerDepartment.isNotBlank()) " • ${log.peerDepartment}" else ""
                Text("${ui.label}$dept", color = ui.color, fontSize = 12.sp)
                Text(formatDateTime(log.startedAt), color = NQColors.Grey, fontSize = 11.sp)
            }
            if (log.durationSec > 0) Text(formatDuration(log.durationSec.toLong()), color = NQColors.TextDark, fontSize = 13.sp)
            if (log.peerDeviceId.isNotBlank()) IconButton(onClick = onCall) { Icon(Icons.Filled.Call, "اتصال", tint = NQColors.Green) }
        }
    }
}

// ====================================================================== Settings

@Composable
fun SettingsTab(vm: MainViewModel) {
    val profile = (vm.profile.collectAsStateWithLifecycle().value as? ProfileLoad.Ready)?.profile
    val conn by vm.connection.collectAsStateWithLifecycle()
    val manual by vm.manualPeers.collectAsStateWithLifecycle()
    val serverStatus by vm.serverStatus.collectAsStateWithLifecycle()
    val serverCfg by vm.serverConfig.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var ipInput by remember { mutableStateOf("") }
    var pinGate by remember { mutableStateOf<(() -> Unit)?>(null) }
    var editProfile by remember { mutableStateOf(false) }
    var newPinDialog by remember { mutableStateOf(false) }

    fun withAdmin(action: () -> Unit) {
        if (profile?.adminPinHash == null) action() else pinGate = action
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            SettingsCard("بيانات الموظف") {
                InfoRow("الاسم", profile?.name)
                InfoRow("كود الموظف", profile?.code)
                InfoRow("القسم", profile?.department)
                InfoRow("اسم الجهاز", profile?.deviceName)
                InfoRow("معرّف الجهاز", profile?.deviceId?.take(13))
                Spacer(Modifier.size(8.dp))
                OutlinedButton(onClick = { withAdmin { editProfile = true } }) { Text("تعديل البيانات") }
            }
        }
        item { SelfTestCard(vm, conn, serverStatus) }
        item { TonesCard(vm) }
        item {
            SettingsCard("حالة الاتصال") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (conn.running) "متصل بالشبكة المحلية" else "غير متصل", fontWeight = FontWeight.SemiBold)
                        Text("عنوان جهازك: ${conn.ip ?: "—"}", color = NQColors.Grey, fontSize = 12.sp)
                    }
                    Switch(checked = conn.running, onCheckedChange = { if (it) vm.goOnline() else vm.goOffline() })
                }
            }
        }
        item {
            ServerCard(
                status = serverStatus,
                savedUrl = serverCfg?.url ?: CommEngine.DEFAULT_SERVER_URL,
                savedCode = serverCfg?.employeeCode ?: profile?.code?.ifBlank { null } ?: CommEngine.DEFAULT_SERVER_CODE,
                savedPin = serverCfg?.pin ?: CommEngine.DEFAULT_SERVER_PIN,
                enabled = serverCfg?.enabled ?: false,
                onSave = vm::saveServerConfig
            )
        }
        item {
            SettingsCard("الاتصال اليدوي بعنوان IP") {
                Text(
                    "استخدم هذا الخيار إذا كانت الشبكة تمنع الاكتشاف التلقائي (Multicast). أدخل عنوان IP لجهاز زميلك الظاهر في إعداداته.",
                    color = NQColors.Grey, fontSize = 12.sp
                )
                Spacer(Modifier.size(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        ipInput, { ipInput = it.filter { c -> c.isDigit() || c == '.' } },
                        placeholder = { Text("192.168.1.25") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { if (vm.addManualPeer(ipInput)) ipInput = "" }) {
                        Icon(Icons.Filled.Add, null); Text("إضافة")
                    }
                }
                manual.forEach { m ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(m.ip, modifier = Modifier.weight(1f))
                        IconButton(onClick = { vm.removeManualPeer(m.ip) }) { Icon(Icons.Filled.Delete, "حذف", tint = NQColors.Red) }
                    }
                }
            }
        }
        item {
            SettingsCard("صلاحيات المسؤول") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, tint = NQColors.Teal)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "كود الموظف لا يمنح أي صلاحيات إدارية. تعديل بيانات الجهاز محمي برمز PIN خاص بالمسؤول.",
                        fontSize = 12.sp, color = NQColors.Grey
                    )
                }
                Spacer(Modifier.size(8.dp))
                OutlinedButton(onClick = { withAdmin { newPinDialog = true } }) {
                    Text(if (profile?.adminPinHash == null) "تعيين رمز المسؤول" else "تغيير رمز المسؤول")
                }
            }
        }
        item {
            SettingsCard("حول التطبيق") {
                val (verName, verCode) = rememberAppVersion()
                InfoRow("الإصدار", verName)
                InfoRow("رقم البناء", verCode.toString())
                InfoRow("منفذ التحكم (UDP)", Ports.CONTROL.toString())
                InfoRow("منفذ الصوت (UDP)", Ports.AUDIO.toString())
                Text("يعمل على شبكة Wi-Fi المحلية، وعبر سيرفر الإنترنت عند تفعيله.", color = NQColors.Grey, fontSize = 12.sp)
            }
        }
    }

    // ---- dialogs
    pinGate?.let { action ->
        var pin by remember { mutableStateOf("") }
        var err by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pinGate = null },
            title = { Text("رمز المسؤول") },
            text = {
                Column {
                    PinField(pin, { pin = it; err = false }, "أدخل رمز PIN")
                    if (err) Text("الرمز غير صحيح", color = NQColors.Red)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        if (vm.verifyPin(pin)) { pinGate = null; action() } else { err = true }
                    }
                }) { Text("تأكيد") }
            },
            dismissButton = { TextButton(onClick = { pinGate = null }) { Text("إلغاء") } }
        )
    }

    if (newPinDialog) {
        var p1 by remember { mutableStateOf("") }
        var p2 by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { newPinDialog = false },
            title = { Text("رمز المسؤول الجديد") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PinField(p1, { p1 = it }, "الرمز (4 أرقام على الأقل)")
                    PinField(p2, { p2 = it }, "تأكيد الرمز")
                    err?.let { Text(it, color = NQColors.Red) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        p1.length < 4 -> err = "الرمز قصير"
                        p1 != p2 -> err = "الرمزان غير متطابقين"
                        else -> { vm.setPin(p1); newPinDialog = false }
                    }
                }) { Text("حفظ") }
            },
            dismissButton = { TextButton(onClick = { newPinDialog = false }) { Text("إلغاء") } }
        )
    }

    if (editProfile && profile != null) {
        var name by remember { mutableStateOf(profile.name) }
        var code by remember { mutableStateOf(profile.code) }
        var dept by remember { mutableStateOf(profile.department) }
        var device by remember { mutableStateOf(profile.deviceName) }
        AlertDialog(
            onDismissRequest = { editProfile = false },
            title = { Text("تعديل بيانات الموظف") },
            text = { ScrollColumn { ProfileFields(name, { name = it }, code, { code = it }, dept, { dept = it }, device, { device = it }) } },
            confirmButton = {
                TextButton(onClick = {
                    if (listOf(name, code, dept, device).all { it.isNotBlank() }) {
                        vm.saveProfile(name, code, dept, device); editProfile = false
                    }
                }) { Text("حفظ") }
            },
            dismissButton = { TextButton(onClick = { editProfile = false }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun ServerCard(
    status: ServerStatus,
    savedUrl: String,
    savedCode: String,
    savedPin: String,
    enabled: Boolean,
    onSave: (String, String, String, Boolean) -> Unit
) {
    var url by remember(savedUrl) { mutableStateOf(savedUrl) }
    var code by remember(savedCode) { mutableStateOf(savedCode) }
    var pin by remember(savedPin) { mutableStateOf(savedPin) }

    SettingsCard("الاتصال عبر الإنترنت (سيرفر NQ)") {
        Text(
            "للتواصل مع الموظفين خارج شبكة الشركة. كل الموظفين المسجّلين على السيرفر يظهرون تلقائياً.",
            color = NQColors.Grey, fontSize = 12.sp
        )
        Spacer(Modifier.size(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val (label, color) = when (status) {
                    ServerStatus.Disabled -> "غير مفعّل" to NQColors.Grey
                    ServerStatus.Connecting -> "جاري الاتصال…" to NQColors.Amber
                    is ServerStatus.Connected -> "متصل كـ ${status.name}" to NQColors.Green
                    is ServerStatus.Error -> status.message to NQColors.Red
                }
                StatusPill(label, color)
            }
            Switch(
                checked = enabled,
                onCheckedChange = { on -> onSave(url, code, pin, on) }
            )
        }
        Spacer(Modifier.size(8.dp))
        OutlinedTextField(
            url, { url = it.trim() }, label = { Text("عنوان السيرفر") },
            placeholder = { Text("call.example.com") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.size(8.dp))
        OutlinedTextField(code, { code = it }, label = { Text("كود الموظف على السيرفر") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.size(8.dp))
        PinField(pin, { pin = it }, "رمز الدخول (من المسؤول)")
        Spacer(Modifier.size(8.dp))
        Button(
            onClick = { onSave(url, code, pin, true) },
            enabled = url.isNotBlank() && code.isNotBlank() && pin.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("حفظ والاتصال") }
    }
}

@Composable
internal fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
            SectionTitle(title)
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = NQColors.Border)
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, color = NQColors.Grey, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value?.ifBlank { "—" } ?: "—", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }
}
