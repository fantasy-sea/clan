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
 * 控制端保活前台服务。
 *
 * 建立连接时即以 `dataSync` 类型进入前台，保证 App 后台仍持续接收远端画面、
 * 发送控制指令与信令心跳；语音通话开始后切换为 `dataSync|microphone`，
 * 使 Android 14+ 后台采集麦克风合法，通话结束再切回 `dataSync`。
 *
 * 服务本身不持有 WebRTC 资源，仅在进入前台/被回收时回调 [ClanApplication.webRtcManager]
 * 与 [ClanApplication.sessionTerminationCoordinator]。
 */
class ControlSessionService : Service() {

    companion object {
        private const val TAG = "ClanControlSvc"
        private const val EXTRA_SESSION_ID = "extra_control_session_id"
        private const val EXTRA_MIC_ACTIVE = "extra_mic_active"
        private const val CHANNEL_ID = "control_session"
        private const val NOTIFICATION_ID = 1002

        /** 同一会话同时只允许一个待确认的类型切换；新请求会让旧请求失败返回。 */
        private val switchResults = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        /** 建立连接时启动；从前台 UI 触发，符合 Android 14+ 后台启动限制。 */
        fun start(context: Context, sessionId: String) {
            val intent = Intent(context, ControlSessionService::class.java)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ControlSessionService::class.java))
        }

        /**
         * 通话开始/结束时切换前台类型；返回的 [CompletableDeferred] 由 `onStartCommand`
         * 在成功/失败时完成，后台启动受限等同步异常也会转成 false。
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
            val intent = Intent(context, ControlSessionService::class.java)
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
        val sid = intent?.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() }
        if (sid == null) {
            Log.w(TAG, "missing session id, stop service")
            stopSelf()
            return START_NOT_STICKY
        }

        val micSwitch = intent?.hasExtra(EXTRA_MIC_ACTIVE) == true
        val requestedMic = if (micSwitch) intent.getBooleanExtra(EXTRA_MIC_ACTIVE, false) else false

        // 通话类型切换：仅当服务已为本会话处于前台时原地切换；否则退回完整启动，
        // 保证 startForegroundService 触发时一定在 5 秒内进入前台，避免 ANR。
        if (micSwitch && sid == sessionId && foregroundStarted) {
            if (requestedMic == microphoneActive) {
                resolveSwitch(sid, true)
                return START_NOT_STICKY
            }
            return try {
                startForeground(NOTIFICATION_ID, buildNotification(requestedMic), foregroundType(requestedMic))
                microphoneActive = requestedMic
                Log.i(TAG, "foreground type switched: mic=$requestedMic session=$sid")
                resolveSwitch(sid, true)
                START_NOT_STICKY
            } catch (error: Exception) {
                // 权限被撤销/类型切换受限时保留原类型；结果回传调用方处理。
                Log.w(TAG, "switch foreground type failed session=$sid", error)
                resolveSwitch(sid, false)
                START_NOT_STICKY
            }
        }

        // 初始启动（或服务被回收后通话回调重建）：同一会话幂等。
        if (sid == sessionId && foregroundStarted && !micSwitch) {
            resolveSwitch(sid, true)
            // 即使已前台也重新确认一次，避免「上次 start 未走到 onControlServiceStarted」时
            // 把控制端会话卡在 Preparing。
            if (!manager().onControlServiceStarted(sid)) {
                stopSelf()
            }
            return START_NOT_STICKY
        }
        sessionId = sid
        startedSessionId = sid

        return try {
            startForeground(NOTIFICATION_ID, buildNotification(requestedMic), foregroundType(requestedMic))
            foregroundStarted = true
            microphoneActive = requestedMic
            resolveSwitch(sid, true)
            // 会话可能已在 startForeground 期间结束：不要留下无主的前台通知。
            if (!manager().onControlServiceStarted(sid)) {
                stopSelf()
            }
            START_NOT_STICKY
        } catch (error: Exception) {
            Log.e(TAG, "startForeground failed", error)
            resolveSwitch(sid, false)
            manager().onControlServiceDestroyed(sid, "无法启动远程控制服务")
            coordinator().onServiceGone(sid, "fgs_start_failed")
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun foregroundType(microphone: Boolean): Int = if (microphone) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    }

    override fun onDestroy() {
        val sid = startedSessionId ?: sessionId
        sessionId = null
        startedSessionId = null
        foregroundStarted = false
        microphoneActive = false
        if (sid != null) {
            resolveSwitch(sid, false)
            manager().onControlServiceDestroyed(sid, "远程控制服务已停止")
            coordinator().onServiceGone(sid, "service_destroyed")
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
            getString(R.string.control_session_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.control_session_notification_text)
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
            R.string.control_session_call_notification_title
        } else {
            R.string.control_session_notification_title
        }
        val text = if (microphone) {
            R.string.control_session_call_notification_text
        } else {
            R.string.control_session_notification_text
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
