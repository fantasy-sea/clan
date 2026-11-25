package com.fantaysea.clan.media

import android.os.SystemClock
import android.util.Log
import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.CallPhase
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.RemoteEvent
import com.fantaysea.clan.data.ws.WsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 把服务端 ERROR 帧解析为「是否需要收敛通话 + 提示文案」。
 *
 * 关键不变量：任何与当前通话关联的 ERROR 都必须返回 shouldConclude=true，
 * 未知错误码走通用兜底文案，绝不再出现 `else -> null ?: return` 静默丢弃。
 * 顶层纯函数（不调用 android.util.Log），便于 JVM 单测直接覆盖。
 */
internal fun resolveCallError(
    event: RemoteEvent.SessionError,
    call: ActiveCall,
): CallManager.CallErrorResolution {
    // 关联校验：不匹配的 ERROR 属于其他请求（如控制指令），不得误关通话弹窗。
    if (event.sessionId != null && event.sessionId != call.sessionId) {
        return CallManager.CallErrorResolution(shouldConclude = false)
    }
    if (event.requestId != null && event.requestId != call.callId) {
        return CallManager.CallErrorResolution(shouldConclude = false)
    }

    val known = when (event.code) {
        "CALL_BUSY" -> "对方正在通话中，请稍后再试"
        "CALL_NOT_ALLOWED" -> "通话请求已被拒绝"
        "CALL_NOT_IN_PROGRESS" -> "通话已结束"
        "CALL_TIMEOUT" -> "对方未接听"
        "DEVICE_OFFLINE" -> "对方不在线，通话已结束"
        "RATE_LIMITED" -> "操作过于频繁，请稍后再试"
        // 旧版后端不支持 CALL_* 时命中，明确指向根因，避免用户反复重试。
        "UNSUPPORTED_MESSAGE" -> "当前服务端版本不支持语音通话，请升级后端后重试"
        else -> null
    }
    return if (known != null) {
        CallManager.CallErrorResolution(shouldConclude = true, message = known)
    } else {
        // 兜底：任何未知错误码也要收敛状态并给出提示，杜绝弹窗卡死。
        CallManager.CallErrorResolution(shouldConclude = true, message = "通话失败，请稍后重试", unknownCode = true)
    }
}

/**
 * 可暂停的协商计时预算：仅统计"传输可用"的时间，断连期间冻结。
 *
 * 时间源可注入，便于 JVM 单测覆盖断连 > 超时阈值、恢复后继续计时等场景。
 * [hardCapMs] 是从开始起的绝对上限，防止连接一直不恢复时 UI 永久停在"正在建立"。
 */
internal class NegotiationBudget(
    private val timeoutMs: Long,
    private val hardCapMs: Long,
    private val nowMs: () -> Long,
) {
    private var startedAt = 0L
    private var activeSince: Long? = null
    private var remainingMs = timeoutMs
    private var started = false

    @Synchronized
    fun start() {
        started = true
        startedAt = nowMs()
        activeSince = startedAt
        remainingMs = timeoutMs
    }

    @Synchronized
    fun pause() {
        val since = activeSince ?: return
        remainingMs -= maxOf(0L, nowMs() - since)
        activeSince = null
    }

    @Synchronized
    fun resume() {
        if (!started || activeSince != null || hardExpired()) return
        activeSince = nowMs()
    }

    @Synchronized
    fun remainingMs(): Long {
        val since = activeSince ?: return maxOf(0L, remainingMs)
        return maxOf(0L, remainingMs - maxOf(0L, nowMs() - since))
    }

    @Synchronized
    fun totalElapsedMs(): Long = if (started) maxOf(0L, nowMs() - startedAt) else 0L

    @Synchronized
    fun hardExpired(): Boolean = totalElapsedMs() >= hardCapMs
}

/**
 * 进程级语音通话总控。
 *
 * 状态源是 [ClanRepository.activeCall]；本类负责把呼叫事件翻译成媒体动作
 * （音频轨、SDP 重协商、音频焦点），并向 UI 暴露提示消息。
 */
class CallManager(
    private val repository: ClanRepository,
    private val webRtc: WebRtcManager,
    private val audioRoute: AudioRouteManager,
    private val callWakeLock: CallWakeLock,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val actionLock = Mutex()

    val callState: StateFlow<ActiveCall?> = repository.activeCall
    val audioState: StateFlow<CallAudioState> = webRtc.callAudioState

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var ringJob: Job? = null
    private var negotiationJob: Job? = null
    private var negotiationStateJob: Job? = null
    private var negotiationBudget: NegotiationBudget? = null
    private var networkLossPrompted = false
    private var wakeLockJob: Job? = null
    private var focusLostJob: Job? = null
    private var mutedByFocus = false
    private var activeSessionId: String? = null

    init {
        observeEvents()
        observeAudioState()
        observeFocus()
    }

    /** 会话已 CONNECTED 后由任一方会话页调用。 */
    suspend fun startCall(sessionId: String, peer: Device) = actionLock.withLock {
        if (repository.activeCall.value != null) {
            prompt("已有通话进行中")
            return@withLock
        }
        activeSessionId = sessionId
        repository.startCall(sessionId, peer)
        startWakeLock()
        scheduleRingTimeout(sessionId)
    }

    /** 被叫方接听/拒绝；权限申请由 UI 完成后调用。 */
    suspend fun respond(accept: Boolean, reason: String? = null) = actionLock.withLock {
        val call = repository.activeCall.value ?: return@withLock
        if (call.isInitiator) return@withLock
        if (!accept) {
            repository.respondCall(call.sessionId, call.callId, false, reason)
            clearTimers()
            return@withLock
        }
        activeSessionId = call.sessionId
        if (!webRtc.prepareAudioForCall(call.sessionId) || !audioRoute.start()) {
            audioRoute.stop()
            repository.respondCall(call.sessionId, call.callId, false, "MIC_UNAVAILABLE")
            clearTimers()
            prompt("无法使用麦克风，通话未接通")
            return@withLock
        }
        repository.respondCall(call.sessionId, call.callId, true)
        startWakeLock()
        scheduleNegotiationTimeout(call.callId, call.sessionId)
        // 控制端接听时，必须由控制端作为 WebRTC Offer 方主动发起音频重协商
        if (webRtc.isController(call.sessionId)) {
            webRtc.createAudioOffer(call.sessionId)
        }
    }

    /** 挂断（通话中）或取消（尚未接通）。 */
    suspend fun hangUp() = actionLock.withLock {
        val call = repository.activeCall.value ?: return@withLock
        if (call.phase == CallPhase.Requesting || call.phase == CallPhase.Ringing) {
            repository.cancelCall(call.sessionId, call.callId)
        } else {
            repository.endCall(call.sessionId, call.callId)
        }
        releaseLocal()
    }

    /** 静音/取消静音；状态同步信令由 repository 发送。 */
    suspend fun toggleMute() = actionLock.withLock {
        val call = repository.activeCall.value ?: return@withLock
        if (!call.inCall) return@withLock
        repository.setCallMuted(call.sessionId, call.callId, !call.localMuted)
    }

    /** 会话结束/页面退出时无条件收敛本地资源，不发送信令。 */
    fun releaseLocal() {
        activeSessionId = null
        clearTimers()
        stopWakeLock()
        focusLostJob?.cancel()
        focusLostJob = null
        audioRoute.stop()
        webRtc.endCallAudio()
        mutedByFocus = false
    }

    /** 通话全程持有部分唤醒锁；定时续期避免长通话超过单次超时。 */
    private fun startWakeLock() {
        callWakeLock.acquire()
        wakeLockJob?.cancel()
        wakeLockJob = scope.launch {
            while (isActive) {
                delay(WAKE_LOCK_REFRESH_MS)
                callWakeLock.refresh()
            }
        }
    }

    private fun stopWakeLock() {
        wakeLockJob?.cancel()
        wakeLockJob = null
        callWakeLock.release()
    }

    private fun observeEvents() {
        scope.launch {
            repository.events.collect { event ->
                when (event) {
                    is RemoteEvent.CallRequest -> {
                        activeSessionId = event.sessionId
                        prompt("${event.caller.deviceName} 请求语音通话")
                    }

                    is RemoteEvent.CallAccepted -> {
                        val call = repository.activeCall.value
                        if (call == null || !call.isInitiator || call.sessionId != event.sessionId) return@collect
                        activeSessionId = event.sessionId
                        ringJob?.cancel()
                        ringJob = null
                        if (!webRtc.prepareAudioForCall(call.sessionId) || !audioRoute.start()) {
                            audioRoute.stop()
                            repository.endCall(call.sessionId, event.callId)
                            releaseLocal()
                            prompt("无法使用麦克风，通话未接通")
                            return@collect
                        }
                        scheduleNegotiationTimeout(event.callId, event.sessionId)
                        // 仅当本端是控制端时才发起 Audio Offer；受控端等待控制端发来的 Offer
                        if (webRtc.isController(event.sessionId)) {
                            webRtc.createAudioOffer(event.sessionId)
                        }
                    }

                    is RemoteEvent.CallRinging -> Unit

                    is RemoteEvent.CallRejected -> {
                        val message = if (event.reason == "MIC_PERMISSION_DENIED" || event.reason == "MIC_UNAVAILABLE") {
                            "对方没有可用的麦克风权限"
                        } else {
                            "对方拒绝通话"
                        }
                        finishRemoteCall(event.callId, event.sessionId, message)
                    }

                    is RemoteEvent.CallCancelled ->
                        finishRemoteCall(event.callId, event.sessionId, "对方已取消通话")

                    is RemoteEvent.CallTimeout ->
                        finishRemoteCall(event.callId, event.sessionId, "对方未接听")

                    is RemoteEvent.CallEnded -> {
                        val reason = when (event.reason) {
                            "RING_TIMEOUT" -> "对方未接听"
                            "ENDED_BY_DEVICE", "DEVICE_OFFLINE", "SERVER_RESTART" -> "通话已结束"
                            else -> "通话已结束"
                        }
                        finishRemoteCall(event.callId, event.sessionId, reason)
                    }

                    is RemoteEvent.CallMuteChanged -> {
                        webRtc.setRemoteMuted(event.muted)
                        prompt(if (event.muted) "对方已静音" else "对方已取消静音")
                    }

                    is RemoteEvent.SessionError -> handleError(event)

                    is RemoteEvent.SessionEnded -> {
                        val currentCall = repository.activeCall.value
                        if (currentCall?.sessionId == event.sessionId || activeSessionId == event.sessionId) {
                            releaseLocal()
                            prompt("会话已结束，通话中断")
                        }
                    }

                    else -> Unit
                }
            }
        }
    }

    private fun observeAudioState() {
        scope.launch {
            var wasNegotiating = false
            webRtc.callAudioState.collect { state ->
                val call = repository.activeCall.value
                if (call == null || !call.inCall) {
                    wasNegotiating = false
                    return@collect
                }
                when (state) {
                    is CallAudioState.Negotiating -> wasNegotiating = true
                    is CallAudioState.Active -> {
                        if (wasNegotiating || call.phase == CallPhase.Negotiating) {
                            cancelNegotiationWatch()
                            repository.markCallActive(call.callId)
                        }
                        wasNegotiating = false
                    }
                    CallAudioState.Idle -> wasNegotiating = false
                }
            }
        }
    }

    private fun observeFocus() {
        scope.launch {
            audioRoute.focusState.collect { focus ->
                when (focus) {
                    CallAudioFocus.TRANSIENT_LOSS -> {
                        val call = repository.activeCall.value
                        if (call != null && call.inCall && !call.localMuted) {
                            mutedByFocus = true
                            repository.setCallMuted(call.sessionId, call.callId, true)
                        }
                    }

                    CallAudioFocus.GRANTED -> {
                        // 焦点恢复：取消挂断宽限，恢复此前被自动静音的本地麦克风。
                        if (focusLostJob != null) {
                            focusLostJob?.cancel()
                            focusLostJob = null
                        }
                        val call = repository.activeCall.value
                        if (mutedByFocus && call != null && call.inCall) {
                            mutedByFocus = false
                            repository.setCallMuted(call.sessionId, call.callId, false)
                        }
                    }

                    CallAudioFocus.LOST -> {
                        val call = repository.activeCall.value ?: return@collect
                        if (call.inCall && !call.localMuted) {
                            mutedByFocus = true
                            repository.setCallMuted(call.sessionId, call.callId, true)
                        }
                        // 不立即挂断：部分 ROM 在切后台瞬间短暂夺走焦点，随后会归还。
                        focusLostJob?.cancel()
                        focusLostJob = scope.launch {
                            delay(FOCUS_LOST_GRACE_MS)
                            if (audioRoute.focusState.value != CallAudioFocus.LOST) {
                                focusLostJob = null
                                return@launch
                            }
                            actionLock.lock()
                            try {
                                val current = repository.activeCall.value ?: return@launch
                                if (audioRoute.focusState.value != CallAudioFocus.LOST) return@launch
                                if (current.inCall) repository.endCall(current.sessionId, current.callId)
                                releaseLocal()
                                repository.clearActiveCall(current.callId)
                                prompt("系统占用音频，通话已结束")
                            } finally {
                                actionLock.unlock()
                                focusLostJob = null
                            }
                        }
                    }

                    CallAudioFocus.NONE -> Unit
                }
            }
        }
    }

    private suspend fun handleError(event: RemoteEvent.SessionError) {
        val call = repository.activeCall.value ?: return
        val resolution = resolveCallError(event, call)
        if (!resolution.shouldConclude) return
        if (resolution.unknownCode) {
            Log.w(TAG, "Unhandled call error: code=${event.code}, message=${event.message}")
        }
        // 与 finishRemoteCall / scheduleRingTimeout 同一收敛范式：清资源 + 清状态 + 提示。
        // 关键：必须清掉 activeCall，否则 Requesting 阶段的弹窗会一直卡到 60 秒超时。
        releaseLocal()
        repository.clearActiveCall(call.callId)
        prompt(resolution.message)
    }

    /** [message] 仅在 [shouldConclude] 为 true 时有意义。 */
    data class CallErrorResolution(
        val shouldConclude: Boolean,
        val message: String = "",
        val unknownCode: Boolean = false,
    )

    private fun finishRemoteCall(callId: String, sessionId: String, message: String) {
        val call = repository.activeCall.value
        // callId 匹配（CALL_RINGING 后），或 sessionId 匹配且发起方还在 Requesting
        // 阶段（CALL_RINGING 还未到达，activeCall 仍持有临时 ID）。
        val matches = call != null && (
            call.callId == callId ||
            (call.sessionId == sessionId && call.isInitiator &&
                call.phase == CallPhase.Requesting)
        )
        if (!matches) return
        releaseLocal()
        // 传 null：无论 callId 是临时值还是 ULID，都强制清掉。
        repository.clearActiveCall(null)
        prompt(message)
    }

    private fun scheduleRingTimeout(sessionId: String) {
        ringJob?.cancel()
        ringJob = scope.launch {
            delay(WebRtcConfig.CALL_RING_TIMEOUT_MS)
            val call = repository.activeCall.value ?: return@launch
            if (call.sessionId != sessionId || call.phase != CallPhase.Requesting) return@launch
            releaseLocal()
            repository.clearActiveCall(call.callId)
            prompt("对方未接听")
        }
    }

    /**
     * 协商超时只在传输可用期间计时：WS 断连时冻结剩余预算，回连后继续。
     * 另有 [WebRtcConfig.CALL_AUDIO_NEGOTIATION_HARD_CAP_MS] 绝对上限，防止永久挂起。
     */
    private fun scheduleNegotiationTimeout(callId: String, sessionId: String) {
        cancelNegotiationWatch()
        val budget = NegotiationBudget(
            timeoutMs = WebRtcConfig.CALL_AUDIO_NEGOTIATION_TIMEOUT_MS,
            hardCapMs = WebRtcConfig.CALL_AUDIO_NEGOTIATION_HARD_CAP_MS,
            nowMs = { SystemClock.elapsedRealtime() },
        )
        budget.start()
        if (repository.realtimeConnectionState.value != WsState.Connected) budget.pause()
        negotiationBudget = budget

        negotiationStateJob = scope.launch {
            repository.realtimeConnectionState.collect { state ->
                if (state == WsState.Connected) {
                    budget.resume()
                } else {
                    budget.pause()
                    if (!networkLossPrompted) {
                        networkLossPrompted = true
                        prompt("网络波动，正在恢复语音…")
                    }
                }
            }
        }

        negotiationJob = scope.launch {
            while (isActive) {
                val hardExpired = budget.hardExpired()
                val remaining = budget.remainingMs()
                if (!hardExpired && remaining > 0L) {
                    delay(minOf(remaining, TIMEOUT_TICK_MS))
                    continue
                }
                // 预算恰好在断连瞬间耗尽：等回连或硬上限，不在无传输时误判。
                if (!hardExpired && repository.realtimeConnectionState.value != WsState.Connected) {
                    delay(TIMEOUT_TICK_MS)
                    continue
                }
                val call = repository.activeCall.value
                if (call == null || call.callId != callId || call.sessionId != sessionId ||
                    call.phase != CallPhase.Negotiating
                ) break
                actionLock.lock()
                try {
                    val current = repository.activeCall.value
                    if (current?.callId == callId && current.phase == CallPhase.Negotiating) {
                        repository.endCall(current.sessionId, current.callId)
                        releaseLocal()
                        prompt("通话建立失败，请重试")
                    }
                } finally {
                    actionLock.unlock()
                }
                break
            }
        }
    }

    private fun cancelNegotiationWatch() {
        negotiationJob?.cancel()
        negotiationJob = null
        negotiationStateJob?.cancel()
        negotiationStateJob = null
        negotiationBudget = null
        networkLossPrompted = false
    }

    private fun clearTimers() {
        ringJob?.cancel()
        ringJob = null
        cancelNegotiationWatch()
    }

    private fun prompt(message: String) {
        Log.i(TAG, message)
        _messages.tryEmit(message)
    }

    private companion object {
        const val TAG = "ClanCall"
        /** 超时轮询步长；足够细以及时收敛，又不至于频繁唤醒。 */
        const val TIMEOUT_TICK_MS = 250L
        /** 唤醒锁续期间隔，需小于 CallWakeLock 的单次持有超时。 */
        const val WAKE_LOCK_REFRESH_MS = 5 * 60 * 1_000L
        /** 焦点被永久夺走后的挂断宽限；期间焦点归还则恢复通话。 */
        const val FOCUS_LOST_GRACE_MS = 4_000L
    }
}
