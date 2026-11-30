package com.fantaysea.clan.media

import android.os.SystemClock
import android.util.Log
import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.CallPhase
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.RemoteEvent
import com.fantaysea.clan.data.ws.WsState
import kotlinx.coroutines.CancellationException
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
 * 只可能在「发起通话」阶段由服务端返回的错误码。
 *
 * 这里刻意用白名单而不是 `CALL_` 前缀：`CALL_NOT_IN_PROGRESS` 表示「该通话已结束」，
 * 可能是上一次通话的迟到帧或重放帧，不能让它把刚发起的新通话收敛掉。
 * 白名单内的错误码只会由 CALL_REQUEST 产生，因此按 sessionId + 主叫身份匹配是安全的。
 */
private val CALL_ESTABLISHING_ERROR_CODES = setOf(
    "CALL_BUSY",
    "CALL_NOT_ALLOWED",
)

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
    val matchesRequestId = event.requestId == null ||
        event.requestId == call.callId ||
        (call.clientRequestId != null && event.requestId == call.clientRequestId)
    // 主叫仍在 Requesting 时 CALL_RINGING 可能尚未到达，本地 callId 还是临时值，
    // 而服务端 ERROR 已带服务端 ULID（或被网关改写过的 ID）：
    // 对发起阶段才可能出现的错误码按 sessionId + 主叫身份兜底，避免等待弹窗卡死。
    val matchesEstablishingCall = !matchesRequestId &&
        call.isInitiator &&
        call.phase == CallPhase.Requesting &&
        event.code in CALL_ESTABLISHING_ERROR_CODES
    if (!matchesRequestId && !matchesEstablishingCall) {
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
 * 判断通话终态事件（Reject/Cancel/Timeout/Ended/Error）是否属于当前通话。
 *
 * 仓库在发出事件之前已经清掉了 [repository.activeCall]，因此这里必须同时接受
 * [current] 与 [tracked] 两个快照：
 * - [current] 非空：正常路径，按 callId 精确匹配；
 * - [current] 为空、[tracked] 非空：终态事件已先被仓库消费，用进程内上次通话快照兜底，
 *   否则 CallManager 会提前 return，既不释放唤醒锁/音频，也不提示"对方拒绝通话"。
 *
 * 主叫方在 CALL_RINGING 到达前只有本地临时 callId，此时用 sessionId + 呼叫方身份兜底；
 * 被叫方(callId 精确匹配)不走这条兜底，避免串到同一会话的下一次通话。
 */
internal fun isTerminalCallEventFor(
    eventCallId: String,
    eventSessionId: String,
    current: ActiveCall?,
    tracked: ActiveCall?,
): Boolean = matchesTerminalCall(eventCallId, eventSessionId, current) ||
    matchesTerminalCall(eventCallId, eventSessionId, tracked)

private fun matchesTerminalCall(
    eventCallId: String,
    eventSessionId: String,
    call: ActiveCall?,
): Boolean {
    if (call == null || call.sessionId != eventSessionId) return false
    if (call.callId == eventCallId || call.clientRequestId == eventCallId) return true
    return call.isInitiator &&
        (call.phase == CallPhase.Requesting || call.phase == CallPhase.Ringing)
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

    /**
     * 最近一次通话的进程内快照。仓库先清状态再发事件，终态处理必须靠它匹配，
     * 否则拒绝/取消/超时事件会被当作"无关事件"丢弃，留下弹窗与媒体资源。
     */
    @Volatile
    private var trackedCall: ActiveCall? = null

    private fun rememberCall() {
        repository.activeCall.value?.let { trackedCall = it }
    }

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
        val active = repository.activeCall.value
        if (active == null || active.sessionId != sessionId) {
            // 发起瞬间已收到终态/错误并收敛，不再补开计时器与唤醒锁。
            return@withLock
        }
        trackedCall = active
        startWakeLock()
        scheduleRingTimeout(sessionId)
    }

    /** 被叫方接听/拒绝；权限申请由 UI 完成后调用。 */
    suspend fun respond(accept: Boolean, reason: String? = null) = actionLock.withLock {
        val call = repository.activeCall.value ?: return@withLock
        if (call.isInitiator) return@withLock
        if (!accept) {
            // 先收敛本地状态再发信令：即使实时连接已断，拒绝按钮也必须立刻关闭弹窗。
            runCatching { repository.respondCall(call.sessionId, call.callId, false, reason) }
                .onFailure { prompt("拒绝通话失败，已关闭通话界面") }
            clearTimers()
            releaseLocal()
            trackedCall = null
            return@withLock
        }
        activeSessionId = call.sessionId
        if (!webRtc.prepareAudioForCall(call.sessionId) || !audioRoute.start()) {
            audioRoute.stop()
            runCatching { repository.respondCall(call.sessionId, call.callId, false, "MIC_UNAVAILABLE") }
            clearTimers()
            releaseLocal()
            trackedCall = null
            prompt("无法使用麦克风，通话未接通")
            return@withLock
        }
        runCatching { repository.respondCall(call.sessionId, call.callId, true) }
            .onFailure {
                releaseLocal()
                repository.clearActiveCall(null)
                trackedCall = null
                prompt("接听失败，请重试")
                return@withLock
            }
        trackedCall = repository.activeCall.value ?: trackedCall
        startWakeLock()
        scheduleNegotiationTimeout(call.callId, call.sessionId)
        // 控制端接听时，必须由控制端作为 WebRTC Offer 方主动发起音频重协商
        if (webRtc.isController(call.sessionId)) {
            webRtc.createAudioOffer(call.sessionId)
        }
    }

    /** 挂断（通话中）或取消（尚未接通）。 */
    suspend fun hangUp() = actionLock.withLock {
        val call = repository.activeCall.value ?: trackedCall ?: return@withLock
        // 无论信令是否发送成功，本地弹窗必须先关闭；否则"取消"按钮会失效，
        // 用户只能等本地兜底超时，期间还可能被误判为对端不在线。
        runCatching {
            if (call.phase == CallPhase.Requesting || call.phase == CallPhase.Ringing) {
                repository.cancelCall(call.sessionId, call.callId)
            } else {
                repository.endCall(call.sessionId, call.callId)
            }
        }.onFailure { prompt("结束通话失败，已关闭通话界面") }
        releaseLocal()
        repository.clearActiveCall(null)
        trackedCall = null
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
                try {
                    when (event) {
                        is RemoteEvent.CallRequest -> {
                            activeSessionId = event.sessionId
                            rememberCall()
                            prompt("${event.caller.deviceName} 请求语音通话")
                        }

                        is RemoteEvent.CallAccepted -> {
                            rememberCall()
                            val call = repository.activeCall.value
                            if (call == null || !call.isInitiator || call.sessionId != event.sessionId) return@collect
                            activeSessionId = event.sessionId
                            ringJob?.cancel()
                            ringJob = null
                            if (!webRtc.prepareAudioForCall(call.sessionId) || !audioRoute.start()) {
                                audioRoute.stop()
                                runCatching { repository.endCall(call.sessionId, event.callId) }
                                    .onFailure { Log.w(TAG, "endCall after mic failure failed: ${it.message}") }
                                repository.clearActiveCall(null)
                                trackedCall = null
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

                        is RemoteEvent.CallRinging -> {
                            // 主叫的 callId 在此处从本地临时值换成服务端 ULID；
                            // 必须同步更新 trackedCall，否则终态事件（ULID）无法与快照匹配。
                            rememberCall()
                        }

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
                            rememberCall()
                            webRtc.setRemoteMuted(event.muted)
                            prompt(if (event.muted) "对方已静音" else "对方已取消静音")
                        }

                        is RemoteEvent.SessionError -> handleError(event)

                        is RemoteEvent.SessionEnded -> {
                            val currentCall = repository.activeCall.value ?: trackedCall
                            if (currentCall?.sessionId == event.sessionId || activeSessionId == event.sessionId) {
                                releaseLocal()
                                repository.clearActiveCall(null)
                                trackedCall = null
                                prompt("会话已结束，通话中断")
                            }
                        }

                        else -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "handle call event failed: ${error.message}")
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
                            runCatching { repository.setCallMuted(call.sessionId, call.callId, true) }
                                .onFailure { Log.w(TAG, "mute on focus transient loss failed: ${it.message}") }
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
                            runCatching { repository.setCallMuted(call.sessionId, call.callId, false) }
                                .onFailure { Log.w(TAG, "unmute on focus granted failed: ${it.message}") }
                        }
                    }

                    CallAudioFocus.LOST -> {
                        val call = repository.activeCall.value ?: return@collect
                        if (call.inCall && !call.localMuted) {
                            mutedByFocus = true
                            runCatching { repository.setCallMuted(call.sessionId, call.callId, true) }
                                .onFailure { Log.w(TAG, "mute on focus loss failed: ${it.message}") }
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
                                if (current.inCall) {
                                    runCatching { repository.endCall(current.sessionId, current.callId) }
                                        .onFailure { Log.w(TAG, "endCall on focus loss failed: ${it.message}") }
                                }
                                releaseLocal()
                                repository.clearActiveCall(current.callId)
                                trackedCall = null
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
        val call = repository.activeCall.value ?: trackedCall ?: return
        val resolution = resolveCallError(event, call)
        if (!resolution.shouldConclude) return
        if (resolution.unknownCode) {
            Log.w(TAG, "Unhandled call error: code=${event.code}, message=${event.message}")
        }
        // 与 finishRemoteCall / scheduleRingTimeout 同一收敛范式：清资源 + 清状态 + 提示。
        // 关键：必须清掉 activeCall 与本进程的 trackedCall，否则 Requesting 阶段的弹窗会卡住，
        // 且后续终态事件会被误当作仍在通话处理。
        releaseLocal()
        repository.clearActiveCall(null)
        trackedCall = null
        prompt(resolution.message)
    }

    /** [message] 仅在 [shouldConclude] 为 true 时有意义。 */
    data class CallErrorResolution(
        val shouldConclude: Boolean,
        val message: String = "",
        val unknownCode: Boolean = false,
    )

    private fun finishRemoteCall(callId: String, sessionId: String, message: String) {
        val current = repository.activeCall.value
        if (!isTerminalCallEventFor(callId, sessionId, current, trackedCall)) return
        releaseLocal()
        // 传 null：无论 callId 是临时值还是 ULID，都强制清掉。
        repository.clearActiveCall(null)
        trackedCall = null
        prompt(message)
    }

    /**
     * 本地兜底只比服务端的 RING_TTL 晚 15 秒：正常情况下终态事件先到达并取消本定时器；
     * 只有信令确实丢失时才由本端收敛，同时主动 cancel 让服务端也立即释放 RINGING 状态，
     * 避免随后再发起通话被 CALL_BUSY 拒绝。
     */
    private fun scheduleRingTimeout(sessionId: String) {
        ringJob?.cancel()
        ringJob = scope.launch {
            delay(WebRtcConfig.CALL_RING_TIMEOUT_MS)
            val call = repository.activeCall.value ?: trackedCall ?: return@launch
            if (call.sessionId != sessionId || !call.isInitiator ||
                call.phase != CallPhase.Requesting
            ) return@launch
            releaseLocal()
            repository.clearActiveCall(null)
            trackedCall = null
            runCatching { repository.cancelCall(sessionId, call.callId) }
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
