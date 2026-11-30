package com.netscope.wifimonitor.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.netscope.wifimonitor.MainActivity
import com.netscope.wifimonitor.R
import com.netscope.wifimonitor.data.Fmt
import com.netscope.wifimonitor.data.TrafficMonitor
import com.netscope.wifimonitor.data.TrafficSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 前台服务：保证界面切到后台后仍然持续采样，并在通知栏显示实时速率。
 */
class TrafficService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var notifyJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        TrafficMonitor.start()
        startForegroundCompat()
        notifyJob = scope.launch {
            TrafficMonitor.snapshot.collect { snapshot ->
                notify(snapshot)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        notifyJob?.cancel()
        scope.cancel()
        TrafficMonitor.stop()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification(TrafficSnapshot.Empty)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notify(snapshot: TrafficSnapshot) {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification(snapshot))
        }
    }

    private fun buildNotification(snapshot: TrafficSnapshot): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("网络监控运行中")
            .setContentText(
                "下载 ${Fmt.rate(snapshot.rxBps)}   上传 ${Fmt.rate(snapshot.txBps)}"
            )
            .setSmallIcon(R.drawable.ic_stat_net)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "网络监控",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示实时上传下载速率"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private companion object {
        const val CHANNEL_ID = "netscope_monitor"
        const val NOTIFICATION_ID = 1001
    }
}
