@file:OptIn(ExperimentalMaterial3Api::class)

package com.nq.callptt.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nq.callptt.MainViewModel
import com.nq.callptt.ProfileLoad
import com.nq.callptt.comm.CallState

object NQColors {
    val Teal = Color(0xFF0F7C7A)
    val DarkTeal = Color(0xFF0A5654)
    val LightTeal = Color(0xFFE7F3F2)
    val Border = Color(0xFFD5E2E1)
    val TextDark = Color(0xFF1C2B2A)
    val Green = Color(0xFF1E9E5A)
    val Red = Color(0xFFD64545)
    val Amber = Color(0xFFE59A1A)
    val Grey = Color(0xFF9AA8A7)
    val Bg = Color(0xFFF5F9F8)
}

@Composable
fun NQTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = NQColors.Teal,
            onPrimary = Color.White,
            primaryContainer = NQColors.LightTeal,
            onPrimaryContainer = NQColors.DarkTeal,
            secondary = NQColors.DarkTeal,
            secondaryContainer = NQColors.LightTeal,
            background = NQColors.Bg,
            surface = Color.White,
            onSurface = NQColors.TextDark,
            surfaceVariant = NQColors.LightTeal,
            outline = NQColors.Border,
            error = NQColors.Red
        ),
        content = content
    )
}

@Composable
fun AppRoot(vm: MainViewModel) {
    val profile by vm.profile.collectAsStateWithLifecycle()
    val call by vm.callState.collectAsStateWithLifecycle()

    when (val p = profile) {
        ProfileLoad.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        ProfileLoad.Missing -> OnboardingScreen(vm)
        is ProfileLoad.Ready -> {
            if (call !is CallState.Idle) CallScreen(call, vm) else MainScaffold(vm)
            VoicemailOfferDialog(vm)
        }
    }
}

@Composable
private fun MainScaffold(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        containerColor = NQColors.Bg,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("NQ Call & PTT", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(8.dp))
                        Text("v${rememberAppVersion().first}", fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = NQColors.DarkTeal, titleContentColor = Color.White, actionIconContentColor = Color.White
                ),
                actions = { IconButton(onClick = vm::refresh) { Icon(Icons.Filled.Refresh, "تحديث") } }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White) {
                NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Filled.Groups, null) }, label = { Text("الموظفين") })
                val unreadVm = vm.voicemails.collectAsStateWithLifecycle().value.count { !it.heard }
                NavigationBarItem(tab == 1, { tab = 1 }, {
                    androidx.compose.material3.BadgedBox(badge = {
                        if (unreadVm > 0) androidx.compose.material3.Badge { Text("$unreadVm") }
                    }) { Icon(Icons.Filled.History, null) }
                }, label = { Text("السجل") })
                NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Filled.Settings, null) }, label = { Text("الإعدادات") })
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> EmployeesTab(vm)
                1 -> HistoryTab(vm)
                else -> SettingsTab(vm)
            }
        }
    }
}

@Composable
private fun OnboardingScreen(vm: MainViewModel) {
    var name by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var dept by remember { mutableStateOf("") }
    var device by remember { mutableStateOf(Build.MODEL ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().background(NQColors.Bg).verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        Box(Modifier.size(84.dp).clip(CircleShape).background(NQColors.Teal), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Call, null, tint = Color.White, modifier = Modifier.size(42.dp))
        }
        Text("NQ Call & PTT", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = NQColors.DarkTeal)
        Text(
            "نظام اتصال الموظفين واللاسلكي عبر شبكة Wi-Fi المحلية — بدون إنترنت أو خوادم",
            textAlign = TextAlign.Center, color = NQColors.Grey
        )
        Spacer(Modifier.height(8.dp))
        ProfileFields(name, { name = it }, code, { code = it }, dept, { dept = it }, device, { device = it })
        error?.let { Text(it, color = NQColors.Red) }
        Button(
            onClick = {
                if (name.isBlank() || code.isBlank() || dept.isBlank() || device.isBlank()) {
                    error = "من فضلك أكمل جميع البيانات"
                } else {
                    vm.saveProfile(name, code, dept, device)
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("بدء الاستخدام", fontWeight = FontWeight.Bold) }
        Text(
            "سيتم إنشاء معرّف فريد لهذا الجهاز وحفظه محلياً.",
            color = NQColors.Grey, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center
        )
    }
}

