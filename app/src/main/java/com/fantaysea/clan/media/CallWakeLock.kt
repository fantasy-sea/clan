package com.fantaysea.clan.media

import android.content.Context
import android.os.PowerManager

/**
 * 语音通话期间的部分唤醒锁。
 *
 * 切后台后系统可能进入 Doze，导致 WebSocket 心跳与 SDP 协商被延后；前台服务只保证
 * 进程优先级，不保证 CPU 唤醒。这里用带超时的 PARTIAL_WAKE_LOCK：即使调用方异常退出，
 * 系统也会在超时后自动释放；正常结束则由 [release] 立即释放。
 */
class CallWakeLock(context: Context) {
    private val wakeLock = context.applicationContext
        .getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Clan:VoiceCall")
        .apply { setReferenceCounted(false) }

    /** 单次持有的最长时长；即使漏掉 release 也不会永久持锁。 */
    private val holdTimeoutMs = 10 * 60 * 1_000L

    @Synchronized
    fun acquire() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(holdTimeoutMs)
        }
    }

    /** 长时间通话时续期：先释放旧的超时锁，再重新申请一个完整周期。 */
    @Synchronized
    fun refresh() {
        if (wakeLock.isHeld) wakeLock.release()
        wakeLock.acquire(holdTimeoutMs)
    }

    @Synchronized
    fun release() {
        if (wakeLock.isHeld) wakeLock.release()
    }
}
