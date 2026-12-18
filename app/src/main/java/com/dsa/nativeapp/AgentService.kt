package com.dsa.nativeapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * 에이전트/빌드 확인이 도는 동안 앱 프로세스와 CPU를 살려두는 포그라운드 서비스.
 * 화면을 끄거나 다른 앱을 봐도 DeepSeek 응답 수집과 빌드 폴링이 이어집니다.
 */
class AgentService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "작업 진행 중"
        val notification = buildNotification(this, text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        acquireWakeLock()
        AppLog.log("백그라운드 서비스 시작 · $text")
        // 프로세스가 죽은 뒤 빈 인텐트로 되살아나 에이전트 없이
        // 포그라운드 서비스와 웨이크락만 남기지 않습니다.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        AppLog.log("백그라운드 서비스 종료")
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "DsaNative:AgentWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            // 최대 작업 시간(에이전트 25분 + 빌드 12분)을 넉넉히 덮는 60분
            wakeLock?.acquire(60 * 60 * 1000L)
        } catch (e: Exception) {
            AppLog.log("웨이크락 획득 실패: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            // 무시
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "dsa_agent"
        private const val NOTIFICATION_ID = 1001
        private const val DONE_NOTIFICATION_ID = 1002
        private const val EXTRA_TEXT = "text"

        fun start(context: Context, text: String) {
            val intent = Intent(context, AgentService::class.java)
                .putExtra(EXTRA_TEXT, text)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                AppLog.log("백그라운드 서비스 시작 실패: ${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, AgentService::class.java))
            } catch (e: Exception) {
                // 무시
            }
        }

        fun notifyDone(context: Context, title: String, text: String) {
            try {
                val manager =
                    context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                ensureChannel(manager)
                val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(openAppIntent(context))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
                manager.notify(DONE_NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                AppLog.log("완료 알림 실패: ${e.message}")
            }
        }

        private fun buildNotification(context: Context, text: String): Notification {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(manager)
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("DSA Native 작업 중")
                .setContentText(text)
                .setContentIntent(openAppIntent(context))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }

        private fun ensureChannel(manager: NotificationManager) {
            if (Build.VERSION.SDK_INT >= 26 &&
                manager.getNotificationChannel(CHANNEL_ID) == null
            ) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "DSA 작업",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "에이전트/빌드 진행 상태"
                }
                manager.createNotificationChannel(channel)
            }
        }

        private fun openAppIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
