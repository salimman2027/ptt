package com.nq.callptt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun rememberNow(intervalMs: Long = 1000): Long {
    val v by produceState(System.currentTimeMillis()) {
        while (true) { delay(intervalMs); value = System.currentTimeMillis() }
    }
    return v
}

@Composable
fun Avatar(initials: String, size: Dp = 46.dp, online: Boolean? = null, bg: Color = NQColors.LightTeal, fg: Color = NQColors.DarkTeal) {
    Box(Modifier.size(size)) {
        Box(
            Modifier.size(size).clip(CircleShape).background(bg),
            contentAlignment = Alignment.Center
        ) {
            Text(initials, color = fg, fontWeight = FontWeight.Bold, fontSize = (size.value / 2.6).sp)
        }
        if (online != null) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .size(size / 4)
                    .clip(CircleShape)
                    .background(if (online) NQColors.Green else NQColors.Grey)
                    .border(2.dp, Color.White, CircleShape)
            )
        }
    }
}

@Composable
fun StatusPill(text: String, color: Color) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(6.dp))
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = NQColors.DarkTeal, fontWeight = FontWeight.Bold)
}

@Composable
fun ProfileFields(
    name: String, onName: (String) -> Unit,
    code: String, onCode: (String) -> Unit,
    dept: String, onDept: (String) -> Unit,
    device: String, onDevice: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(name, onName, label = { Text("اسم الموظف") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(code, onCode, label = { Text("كود الموظف") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(dept, onDept, label = { Text("القسم") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(device, onDevice, label = { Text("اسم الجهاز") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
fun PinField(value: String, onChange: (String) -> Unit, label: String) {
    var visible by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    OutlinedTextField(
        value, { v -> onChange(v.filter { it.isDigit() }.take(8)) },
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        visualTransformation = if (visible) androidx.compose.ui.text.input.VisualTransformation.None
            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
        trailingIcon = {
            androidx.compose.material3.IconButton(onClick = { visible = !visible }) {
                androidx.compose.material3.Icon(
                    if (visible) androidx.compose.material.icons.Icons.Filled.VisibilityOff
                    else androidx.compose.material.icons.Icons.Filled.Visibility,
                    contentDescription = if (visible) "إخفاء الرمز" else "إظهار الرمز",
                    tint = NQColors.Teal
                )
            }
        },
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
fun ScrollColumn(content: @Composable () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) { content(); Spacer(Modifier.height(4.dp)) }
}

private val timeFmt = SimpleDateFormat("hh:mm a", Locale.ENGLISH)
private val dateTimeFmt = SimpleDateFormat("yyyy/MM/dd  hh:mm a", Locale.ENGLISH)

fun formatTime(ms: Long): String = timeFmt.format(Date(ms))
fun formatDateTime(ms: Long): String = dateTimeFmt.format(Date(ms))

fun formatDuration(sec: Long): String = "%02d:%02d".format(Locale.ENGLISH, sec / 60, sec % 60)

fun lastSeenText(online: Boolean, lastSeen: Long, now: Long): String {
    if (online) return "متصل الآن"
    val d = (now - lastSeen) / 1000
    return when {
        d < 60 -> "آخر ظهور منذ $d ث"
        d < 3600 -> "آخر ظهور منذ ${d / 60} د"
        else -> "آخر ظهور ${formatTime(lastSeen)}"
    }
}

/** Real installed version, e.g. "1.3.12 (بناء 22)" — read from the APK, so it's always correct. */
@Composable
fun rememberAppVersion(): Pair<String, Long> {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    return androidx.compose.runtime.remember {
        try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            (pi.versionName ?: "?") to code
        } catch (_: Exception) { "?" to 0L }
    }
}
