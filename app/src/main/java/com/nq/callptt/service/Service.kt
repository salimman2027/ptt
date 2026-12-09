package com.nq.callptt.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.nq.callptt.AppGraph
import com.nq.callptt.MainActivity
import com.nq.callptt.R
import com.nq.callptt.net.Peer

object Notifications {
    const val CH_SERVICE = "nq_service"
    const val CH_CALL = "nq_calls"
    const val CH_ALERT = "nq_alerts"
    const val ID_SERVICE = 1
    const val ID_CALL = 2
    private var alertId = 100

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "خدمة الاتصال", NotificationManager.IMPORTANCE_LOW).apply {
                description = "تشغيل الاتصال واللاسلكي في الخلفية"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_CALL, "المكالمات الواردة", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // ringtone is played by the app
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "تنبيهات الموظفين", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openAppIntent(ctx: Context, action: String? = null, incoming: Boolean = false): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            this.action = action
            putExtra(MainActivity.EXTRA_INCOMING, incoming)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val req = (action ?: "open").hashCode() + if (incoming) 1 else 0
        return PendingIntent.getActivity(ctx, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun service(ctx: Context): Notification {
        val stop = PendingIntent.getService(
            ctx, 9, Intent(ctx, CommService::class.java).setAction(CommService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(ctx, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_nq)
            .setContentTitle("NQ Call & PTT متصل")
            .setContentText("جاهز لاستقبال المكالمات واللاسلكي على شبكة Wi-Fi")
            .setOngoing(true)
            .setContentIntent(openAppIntent(ctx))
            .addAction(0, "إيقاف الاتصال", stop)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun showIncomingCall(ctx: Context, peer: Peer) {
        if (!canNotify(ctx)) return
        val reject = PendingIntent.getBroadcast(
            ctx, 11, Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.ACTION_REJECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CH_CALL)
            .setSmallIcon(R.drawable.ic_stat_nq)
            .setContentTitle("مكالمة واردة")
            .setContentText("${peer.name} • ${peer.department}")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openAppIntent(ctx, incoming = true))
            .setFullScreenIntent(openAppIntent(ctx, incoming = true), true)
            .addAction(0, "رد", openAppIntent(ctx, MainActivity.ACTION_ACCEPT_CALL, incoming = true))
            .addAction(0, "رفض", reject)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(ID_CALL, n) } catch (_: SecurityException) {}
    }

    fun cancelCall(ctx: Context) {
        NotificationManagerCompat.from(ctx).cancel(ID_CALL)
    }

    @SuppressLint("MissingPermission")
    fun showAlert(ctx: Context, from: String, text: String) {
        if (!canNotify(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_nq)
            .setContentTitle("تنبيه من $from")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(ctx))
            .build()
        try { NotificationManagerCompat.from(ctx).notify(alertId++, n) } catch (_: SecurityException) {}
    }

    private fun canNotify(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

/** Keeps sockets, discovery and audio alive while employees are "online". */
class CommService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppGraph.engine.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        AppGraph.engine.start()
        return START_STICKY
    }

    private fun startInForeground(): Boolean {
        val n = Notifications.service(this)
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val base = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        val withMic = if (micGranted && Build.VERSION.SDK_INT >= 30) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else base
        return try {
            ServiceCompat.startForeground(this, Notifications.ID_SERVICE, n, withMic)
            true
        } catch (e: Exception) {
            // e.g. restarted from background on Android 14: microphone type not allowed → fall back.
            Log.w("NQService", "startForeground with mic failed, retrying", e)
            try {
                ServiceCompat.startForeground(this, Notifications.ID_SERVICE, n, base); true
            } catch (e2: Exception) {
                Log.e("NQService", "startForeground failed", e2); false
            }
        }
    }

    override fun onDestroy() {
        AppGraph.engine.stop()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.nq.callptt.STOP"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, CommService::class.java))
        }

        fun stop(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, CommService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {
                AppGraph.engine.stop()
            }
        }
    }
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REJECT) AppGraph.engine.calls.reject()
    }

    companion object {
        const val ACTION_REJECT = "com.nq.callptt.REJECT_CALL"
    }
}
