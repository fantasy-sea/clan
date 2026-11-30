package com.fantaysea.clan.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fantaysea.clan.ClanApplication
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import com.fantaysea.clan.MainActivity
import com.fantaysea.clan.R

/**
 * 屏幕捕获前台服务。
 *
 * Android 14+ 要求：应用必须先以 `mediaProjection` 类型进入前台，才能调用
 * `MediaProjectionManager.getMediaProjection()`。因此本服务只做三件事：
 * 1. 立刻 `startForeground`（通知渠道在 onCreate 建好）；
 * 2. 通知 [com.fantaysea.clan.media.WebRtcManager] 创建 MediaProjection / PeerConnection；
 * 3. 服务被系统回收时回调 manager 收敛会话。
 *
 * 采集本身由 manager 持有的 `ScreenCapturerAndroid` 完成，服务不直接持有 VideoTrack。
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ClanScreenCapture"
        private const val EXTRA_SESSION_ID = "extra_session_id"
        private const val EXTRA_MIC_ACTIVE = "extra_mic_active"
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 1001

        /** 同一会话同时只允许一个待确认的类型切换；新请求会让旧请求失败返回。 */
        private val switchResults = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        fun start(context: Context, sessionId: String) {
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }

        /**
         * 通话开始/结束时切换前台类型到 mediaProjection|microphone，保证后台采集合法。
         * 返回的 [CompletableDeferred] 由 `onStartCommand` 在成功/失败时完成；
         * 后台启动受限等同步异常也在本方法内转成 false，避免调用方无限等待。
         */
        fun setCallAudioActive(
            context: Context,
            sessionId: String,
            active: Boolean,
        ): CompletableDeferred<Boolean> {
            val deferred = CompletableDeferred<Boolean>()
            switchResults.put(sessionId, deferred)?.let {
                if (!it.isCompleted) it.complete(false)
            }
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(EXTRA_MIC_ACTIVE, active)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: Exception) {
                Log.w(TAG, "request foreground audio type failed session=$sessionId", error)
                if (switchResults.remove(sessionId) === deferred && !deferred.isCompleted) {
                    deferred.complete(false)
                }
            }
            return deferred
        }

        private fun resolveSwitch(sessionId: String, ok: Boolean) {
            switchResults.remove(sessionId)?.let { if (!it.isCompleted) it.complete(ok) }
        }
    }

    private var sessionId: String? = null
    /** 本实例 startForeground 成功时对应的会话；onDestroy 必须上报它，不能用可能已被新 start 覆盖的 [sessionId]。 */
    private var startedSessionId: String? = null
    private var foregroundStarted = false
    private var microphoneActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val activeSessionId = intent?.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() }
        if (activeSessionId == null) {
            Log.w(TAG, "missing session id, stop service")
            stopSelf()
            return START_NOT_STICKY
        }
        val micSwitch = intent?.hasExtra(EXTRA_MIC_ACTIVE) == true
        val requestedMic = if (micSwitch) intent.getBooleanExtra(EXTRA_MIC_ACTIVE, false) else false

        // 通话类型切换：仅当服务已为本会话处于前台时原地切换；否则退回完整启动，
        // 保证 startForegroundService 触发时一定在 5 秒内进入前台，避免 ANR。
        if (micSwitch && activeSessionId == sessionId && foregroundStarted) {
            if (requestedMic == microphoneActive) {
                resolveSwitch(activeSessionId, true)
                return START_NOT_STICKY
            }
            return try {
                startForeground(NOTIFICATION_ID, buildNotification(requestedMic), foregroundType(requestedMic))
                microphoneActive = requestedMic
                Log.i(TAG, "foreground type switched: mic=$requestedMic session=$activeSessionId")
                resolveSwitch(activeSessionId, true)
                START_NOT_STICKY
            } catch (error: Exception) {
                // 类型切换失败保留原类型；结果回传调用方，由 CallManager 拒接或后续重试。
                Log.w(TAG, "switch foreground type failed session=$activeSessionId", error)
                resolveSwitch(activeSessionId, false)
                START_NOT_STICKY
            }
        }

        if (sessionId == activeSessionId && foregroundStarted && !micSwitch) {
            resolveSwitch(activeSessionId, true)
            // 即使本实例已在为同一会话前台，也要让 manager 幂等确认媒体已创建；
            // 直接 return 会在「上次 start 未走到 onCaptureServiceStarted」时把会话卡在 Preparing。
            if (!manager().onCaptureServiceStarted(activeSessionId)) {
                stopSelf()
            }
            return START_NOT_STICKY
        }
        sessionId = activeSessionId
        startedSessionId = activeSessionId

        return try {
            startForeground(NOTIFICATION_ID, buildNotification(requestedMic), foregroundType(requestedMic))
            foregroundStarted = true
            microphoneActive = requestedMic
            resolveSwitch(activeSessionId, true)
            // 会话可能已在 startForeground 期间被结束/替换：不要留下无主的前台通知。
            if (!manager().onCaptureServiceStarted(activeSessionId)) {
                stopSelf()
            }
            START_NOT_STICKY
        } catch (error: Exception) {
            // 常见原因：后台启动受限、通知渠道/权限异常、服务类型未声明。
            Log.e(TAG, "startForeground failed", error)
            resolveSwitch(activeSessionId, false)
            manager().onCaptureServiceDestroyed(activeSessionId, "无法启动屏幕共享服务")
            coordinator().onServiceGone(activeSessionId, "fgs_start_failed")
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun foregroundType(microphone: Boolean): Int = if (microphone) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    }

    override fun onDestroy() {
        val activeSessionId = startedSessionId ?: sessionId
        sessionId = null
        startedSessionId = null
        foregroundStarted = false
        microphoneActive = false
        if (activeSessionId != null) {
            resolveSwitch(activeSessionId, false)
            manager().onCaptureServiceDestroyed(activeSessionId, "屏幕共享服务已停止")
            coordinator().onServiceGone(activeSessionId, "service_destroyed")
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        (startedSessionId ?: sessionId)?.let { coordinator().onServiceGone(it, "task_removed") }
        super.onTaskRemoved(rootIntent)
    }

    private fun manager() = (application as ClanApplication).webRtcManager

    private fun coordinator() = (application as ClanApplication).sessionTerminationCoordinator

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.screen_capture_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.screen_capture_notification_text)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(microphone: Boolean): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (microphone) {
            R.string.screen_capture_call_notification_title
        } else {
            R.string.screen_capture_notification_title
        }
        val text = if (microphone) {
            R.string.screen_capture_call_notification_text
        } else {
            R.string.screen_capture_notification_text
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_clan_logo)
            .setContentTitle(getString(title))
            .setContentText(getString(text))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
