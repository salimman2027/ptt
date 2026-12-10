package com.nq.callptt

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nq.callptt.comm.CallState
import com.nq.callptt.ui.AppRoot
import com.nq.callptt.ui.NQTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == false) {
                Toast.makeText(this, "صلاحية الميكروفون مطلوبة للمكالمات واللاسلكي", Toast.LENGTH_LONG).show()
            }
            // Restart foreground service so it picks up the microphone type now that permission exists.
            if (vm.profile.value is ProfileLoad.Ready) vm.goOnline()
        }

    /**
     * Side volume buttons: while a voice message is open (playing or paused), a press pauses it
     * or continues it instead of changing the volume. Otherwise they work normally.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (isVolumeKey(keyCode)) {
            // Ringing: side button = "busy, I'll call you back" + caller can leave a voice message
            if (vm.callState.value is com.nq.callptt.comm.CallState.Incoming) {
                if (event.repeatCount == 0) vm.declineBusy()
                return true
            }
            if (event.repeatCount > 0 && vm.voicemailPlayback.value != null) return true
            if (event.repeatCount == 0 && vm.vmToggleByKey()) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (isVolumeKey(keyCode) && vm.voicemailPlayback.value != null) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(k: Int) =
        k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN || k == android.view.KeyEvent.KEYCODE_VOLUME_UP

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NQTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    AppRoot(vm)
                }
            }
        }
        requestNeededPermissions()

        lifecycleScope.launch {
            var started = false
            vm.profile.collect { p ->
                if (p is ProfileLoad.Ready && !started) { started = true; vm.goOnline() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.events.collect { Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show() }
            }
        }
        lifecycleScope.launch {
            vm.callState.collect { applyCallWindowFlags(it !is CallState.Idle) }
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_ACCEPT_CALL) {
            AppGraph.engine.calls.accept()
            intent?.action = null
        }
    }

    @Suppress("DEPRECATION")
    private fun applyCallWindowFlags(inCall: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(inCall)
            setTurnScreenOn(inCall)
        } else {
            val f = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (inCall) window.addFlags(f) else window.clearFlags(f)
        }
        if (inCall) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun requestNeededPermissions() {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    companion object {
        const val ACTION_ACCEPT_CALL = "com.nq.callptt.ACCEPT_CALL"
        const val EXTRA_INCOMING = "incoming"
    }
}
