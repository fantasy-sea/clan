package com.fantaysea.clan.session

import android.util.Log
import com.fantaysea.clan.data.PendingSessionStore
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.RemoteEvent
import com.fantaysea.clan.media.CallManager
import com.fantaysea.clan.media.WebRtcManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话结束统一收口协调器。
 *
 * 职责：
 * 1. 把控制端/被控端所有"主动结束"路径统一到 [end]（本地资源释放 + REST 结束），
 *    消除两端结束路径不对称；
 * 2. 前台服务被回收 / 任务划掉 / 崩溃等异常场景，通过 [onServiceGone] / [onFatalCrash]
 *    落盘并尽力补发；
 * 3. 冷启动 / 重连 / 回前台时通过 [drainPendingEnds] 扫描待结束队列补发 endSession。
 *
 * 递归防护：正常结束路径进入 [end] 时把 sessionId 放入 `ending` 集合，
 * 期间 teardown 停前台服务触发的 onServiceGone 会被忽略，避免
 * "end → teardown → 服务 onDestroy → onServiceGone → end" 的循环。
 */
class SessionTerminationCoordinator(
    private val repository: ClanRepository,
    private val webRtc: WebRtcManager,
    private val callManager: CallManager,
    private val pending: PendingSessionStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ending = ConcurrentHashMap.newKeySet<String>()
    private val draining = AtomicBoolean(false)
    private var observing = AtomicBoolean(false)

    /**
     * 统一正常结束：顺序固定为 本地释放 → 清通话 → 媒体 teardown → REST endSession。
     * 幂等：同一 sessionId 同时只有一个 end 流程在跑。
     */
    suspend fun end(sessionId: String, reason: String = "user") {
        if (!ending.add(sessionId)) return
        try {
            Log.i(TAG, "end session=$sessionId reason=$reason")
            val activeCall = repository.activeCall.value
            if (activeCall != null && activeCall.sessionId == sessionId) {
                runCatching { repository.endCall(sessionId, activeCall.callId) }
            }
            callManager.releaseLocal()
            repository.clearActiveCall()
            webRtc.stopFor(sessionId)
            repository.endSession(sessionId)
        } finally {
            ending.remove(sessionId)
        }
    }

    /**
     * 前台服务销毁 / onTaskRemoved 入口。若该会话正在正常结束流程中则忽略，
     * 否则按异常退出处理（落盘 + 尽力补发）。
     */
    fun onServiceGone(sessionId: String, reason: String) {
        if (ending.contains(sessionId)) return
        markAbnormal(sessionId, reason)
    }

    /** 异常退出：同步落盘待结束记录，再尽力在进程存活时补发一次。 */
    fun markAbnormal(sessionId: String, reason: String) {
        if (sessionId.isBlank()) return
        val role = repository.activeSession.value
            ?.takeIf { it.info.sessionId == sessionId }
            ?.role
        if (role != null) pending.add(sessionId, role)
        Log.w(TAG, "mark abnormal session=$sessionId reason=$reason role=$role")
        scope.launch {
            runCatching { end(sessionId, "abnormal_$reason") }
                .onFailure { Log.w(TAG, "abnormal end failed session=$sessionId", it) }
        }
    }

    /** 崩溃兜底：仅同步落盘，绝不在崩溃线程做网络/协程调用（不可靠）。 */
    fun onFatalCrash(t: Throwable) {
        val active = repository.activeSession.value ?: return
        pending.add(active.info.sessionId, active.role)
        Log.e(TAG, "fatal crash, pending end session=${active.info.sessionId}", t)
    }

    /** 订阅实时事件：RealtimeReady（冷启动认证完成 / 重连）时扫描待结束队列。 */
    fun startObserving() {
        if (!observing.compareAndSet(false, true)) return
        scope.launch {
            repository.events.collect { event ->
                if (event is RemoteEvent.RealtimeReady) drainPendingEnds()
            }
        }
    }

    /** App 回到前台时补发一次，覆盖 WebSocket 尚未 Ready 的窗口。 */
    fun onAppForeground() {
        drainPendingEnds()
    }

    /** 扫描待结束队列补发 endSession（委托仓库，它持有 REST/api 与去重逻辑）。 */
    fun drainPendingEnds() {
        if (!draining.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.drainPendingEnds()
            } finally {
                draining.set(false)
            }
        }
    }

    companion object {
        private const val TAG = "ClanSessionTermination"
    }
}
