package com.fantaysea.clan.data.repository

import android.util.Log
import com.fantaysea.clan.data.DeviceCredentialStore
import com.fantaysea.clan.data.DeviceCredentials
import com.fantaysea.clan.data.DeviceIdentifiers
import com.fantaysea.clan.data.PendingSessionStore
import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.ActiveSession
import com.fantaysea.clan.data.model.CallPhase
import com.fantaysea.clan.data.model.ControlCommand
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.model.IceCandidate
import com.fantaysea.clan.data.model.LocalPermissions
import com.fantaysea.clan.data.model.PairingCode
import com.fantaysea.clan.data.model.SessionInfo
import com.fantaysea.clan.data.model.SessionRole
import com.fantaysea.clan.data.model.SessionStatus
import com.fantaysea.clan.data.model.applySessionStarted
import com.fantaysea.clan.data.remote.ApiEnvelope
import com.fantaysea.clan.data.remote.BindingResponse
import com.fantaysea.clan.data.remote.ClanApi
import com.fantaysea.clan.data.remote.CreateSessionRequest
import com.fantaysea.clan.data.remote.DeviceResponse
import com.fantaysea.clan.data.remote.PairingVerifyRequest
import com.fantaysea.clan.data.remote.RegisterDeviceRequest
import com.fantaysea.clan.data.remote.RenameDeviceRequest
import com.fantaysea.clan.data.remote.SessionCallResponse
import com.fantaysea.clan.data.remote.SessionResponse
import com.fantaysea.clan.data.ws.OkHttpWebSocketClient
import com.fantaysea.clan.data.ws.WsEventMapper
import com.fantaysea.clan.data.ws.WsFailure
import com.fantaysea.clan.data.ws.WsProtocol
import com.fantaysea.clan.data.ws.WsState
import com.fantaysea.clan.data.ws.WebSocketClient
import com.fantaysea.clan.media.resolveCallError
import java.time.Instant
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlin.time.Duration.Companion.milliseconds

class RealClanRepository(
    private val api: ClanApi,
    private val credentialStore: DeviceCredentialStore,
    private val realtime: WebSocketClient = OkHttpWebSocketClient(),
    private val realtimeUrl: String? = null,
    private val json: Json = defaultJson,
    private val pendingSessions: PendingSessionStore = PendingSessionStore.noOp(),
) : ClanRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val draining = AtomicBoolean(false)
    //开发阶段 静态声明用于告知前端目前服务端支持了哪些功能
    override val capabilities: Set<BackendCapability> = setOf(
        BackendCapability.DEVICE_IDENTITY,
        BackendCapability.DEVICE_BINDINGS,
        BackendCapability.PAIRING,
        BackendCapability.CONTROL_SESSIONS,
        BackendCapability.REALTIME_SIGNALING,
    )
    private val mutableSelf = MutableStateFlow<Device?>(null)
    override val self: StateFlow<Device?> = mutableSelf.asStateFlow()
    private val mutableEvents = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<RemoteEvent> = mutableEvents.asSharedFlow()

    private val mutableActiveSession = MutableStateFlow<ActiveSession?>(null)
    override val activeSession: StateFlow<ActiveSession?> = mutableActiveSession.asStateFlow()

    /**
     * 唯一写入 activeSession 的入口：会话建立即同步落盘到待结束队列（写前日志）。
     * value == null 时不删除 pending —— 删除只由"服务端确认终态"触发，避免
     * endSession 网络失败时丢失补发记录。
     */
    private fun setActiveSession(value: ActiveSession?) {
        mutableActiveSession.value = value
        if (value != null) {
            pendingSessions.add(value.info.sessionId, value.role)
        }
    }
    private val mutableActiveCall = MutableStateFlow<ActiveCall?>(null)
    override val activeCall: StateFlow<ActiveCall?> = mutableActiveCall.asStateFlow()
    override val realtimeConnectionState: StateFlow<WsState> = realtime.state
    private val mutableLocalPermissions = MutableStateFlow(LocalPermissions())
    override val localPermissions: StateFlow<LocalPermissions> = mutableLocalPermissions.asStateFlow()

    /** 被控端收到 CONTROL_REQUEST 后暂存控制方，接受时用于构造 ActiveSession。 */
    private val pendingControlRequests = ConcurrentHashMap<String, Device>()
    private val requestSequence = AtomicLong()

    /** 服务端在 AUTH_SUCCESS 中声明支持 SIGNAL_ACK；旧版服务端不发此帧。 */
    @Volatile
    private var signalAckSupported = false

    /** 拒绝瞬间若 WS 暂未就绪，暂存待重连后补发，避免主叫一直等到振铃超时。 */
    private data class PendingCallReject(
        val sessionId: String,
        val callId: String,
        val frame: String,
        val expiresAtMs: Long,
    )

    private val pendingCallRejects = ConcurrentLinkedQueue<PendingCallReject>()

    /** 会话终态事件去重：WS 推送与 REST 对账可能同时发现结束，只发一次以免 UI 连续返回。 */
    private val emittedSessionEnds = ConcurrentHashMap<String, Long>()

    private fun shouldEmitSessionEnd(sessionId: String): Boolean {
        val now = System.currentTimeMillis()
        emittedSessionEnds.entries.removeIf { now - it.value > SESSION_END_DEDUP_TTL_MS }
        return emittedSessionEnds.putIfAbsent(sessionId, now) == null
    }

    init {
        scope.launch {
            realtime.incoming.collect { frame ->
                if (frame.type == "AUTH_SUCCESS") {
                    signalAckSupported = frame.payload?.get("signalAck")?.jsonPrimitive?.booleanOrNull == true
                }
                val event = WsEventMapper.map(frame) ?: return@collect
                // 状态同步失败不能中断事件流；可见状态仍可由 REST 对账兜底。
                val applied = runCatching { applySessionEvent(event) }.isSuccess
                // 会话事件也进服务端重放缓存：必须先落地状态再 ACK，ACK 后服务端会删缓存。
                if (applied) ackSignalIfNeeded(event, frame.requestId?.takeIf { it.isNotBlank() })
                // SESSION_ENDED 不进服务端信令重放缓存的旧后端上仍可能重复推送；同一会话只广播一次。
                if (event !is RemoteEvent.SessionEnded || shouldEmitSessionEnd(event.sessionId)) {
                    mutableEvents.emit(event)
                }
            }
        }
        // 被控端离线时收不到 SESSION_ENDED，仅靠重连/前台对账会延迟退出"正在被控制"。
        // 活动会话期间定期按 sessionId 查一次终态，建立阶段提速到 2 秒，尽快收敛两侧 UI 与通话状态。
        scope.launch {
            while (isActive) {
                val status = mutableActiveSession.value?.info?.status
                val hasCall = mutableActiveCall.value != null
                val interval = if (status == SessionStatus.CONNECTED && !hasCall) {
                    SESSION_RECONCILE_INTERVAL_MS
                } else {
                    SESSION_RECONCILE_FAST_INTERVAL_MS
                }
                delay(interval)
                if (mutableActiveSession.value != null) reconcileCurrentSession()
            }
        }
    }

    /**
     * 确认已处理的服务端帧，删除重放缓存项；失败不影响媒体处理。
     *
     * SDP/ICE/CALL_* 的 requestId 由发送方生成或服务端放在 requestId 字段；
     * 会话事件（`session_evt_*`）只能从原始帧取 requestId，故由调用方传入 [frameRequestId]。
     */
    private fun ackSignalIfNeeded(event: RemoteEvent, frameRequestId: String?) {
        if (!signalAckSupported) return
        when (event) {
            is RemoteEvent.WebRtcOffer -> sendSignalAck(event.sessionId, event.requestId)
            is RemoteEvent.WebRtcAnswer -> sendSignalAck(event.sessionId, event.requestId)
            is RemoteEvent.IceCandidateEvent -> sendSignalAck(event.sessionId, event.requestId)
            // CALL_* 终态也会进服务端重放缓存；确认后删除，避免重连后再次弹出旧提示。
            is RemoteEvent.CallAccepted -> sendSignalAck(event.sessionId, event.callId)
            is RemoteEvent.CallRejected -> sendSignalAck(event.sessionId, event.callId)
            is RemoteEvent.CallCancelled -> sendSignalAck(event.sessionId, event.callId)
            is RemoteEvent.CallTimeout -> sendSignalAck(event.sessionId, event.callId)
            is RemoteEvent.CallEnded -> sendSignalAck(event.sessionId, event.callId)
            // 建立阶段关键帧（CONTROL_RESULT/SESSION_CONNECTED）与终态已进重放缓存；
            // 只有 requestId 以 session_evt_ 开头时才有可删除的缓存项。
            is RemoteEvent.SessionStarted -> ackSessionEvent(event.sessionId, frameRequestId)
            is RemoteEvent.SessionConnected -> ackSessionEvent(event.sessionId, frameRequestId)
            is RemoteEvent.SessionEnded -> ackSessionEvent(event.sessionId, frameRequestId)
            is RemoteEvent.ControlResult -> ackSessionEvent(event.sessionId, frameRequestId)
            // CONTROL_REQUEST 也进服务端重放缓存；确认后删除，避免重连后重复弹确认框。
            is RemoteEvent.ControlRequest -> ackSessionEvent(event.sessionId, frameRequestId)
            else -> Unit
        }
    }

    private fun ackSessionEvent(sessionId: String, requestId: String?) {
        if (requestId.isNullOrBlank() || !requestId.startsWith(SESSION_EVENT_REQUEST_PREFIX)) return
        sendSignalAck(sessionId, requestId)
    }

    private fun sendSignalAck(sessionId: String, requestId: String?) {
        if (requestId.isNullOrBlank()) return
        runCatching { sendRealtime(WsProtocol.signalAckMessage(sessionId, requestId)) }
            .onFailure { Log.w(TAG, "send SIGNAL_ACK failed: ${it.message}") }
    }

    /**
     * 协程互斥锁，用于控制多个协程对共享资源的并发访问，避免多个协程同时修改同一份数据而导致问题
     */
    private val initializationMutex = Mutex()

    override suspend fun initializeSelf(registration: DeviceRegistration): Device =
        //withLock：获取锁执行创建协程执行代码随后自动释放锁
        initializationMutex.withLock {
            //如果已经有设备信息，直接返回
            val cached = mutableSelf.value
            if (cached != null) {
                startRealtime()
                return@withLock cached
            }
            val identifiers = registration.identifiers
            //从本机存储中读取是否有设备凭证，没有则进行注册流程。
            //已有凭据时即使本次读不到标识也允许继续用 /me 启动；只有真正注册时才强制要求标识。
            val cachedCredentials = credentialStore.load()
            if (cachedCredentials == null && identifiers.isEmpty()) {
                throw ClanApiException(null, null, "无法读取设备标识，无法完成注册")
            }
            var credentials = cachedCredentials ?: register(registration)
            // 老版本只上报过 ANDROID_ID。若升级后第一次拿到 OAID，再注册一次把它补挂到
            // 同一档案；只在 ANDROID_ID 可用于匹配时才尝试，避免 OAID 重置后误建新档案。
            if (needsOaidEnrichment(credentials, identifiers)) {
                credentials = try {
                    register(registration)
                } catch (_: ClanServiceException) {
                    // 补挂是 best-effort：429/网络/40006 都不阻塞已有凭证继续使用。
                    credentials
                }
            }
            val device = try {
                //拿到设备凭证后获取当前设备信息
                loadCurrentDevice(credentials.deviceToken)
            } catch (error: ClanApiException) {
                //设备凭据获取设备信息遇到问题，判断是否为无效令牌。是的话重新注册，不是的话问题不简单
                if (error.businessCode != INVALID_DEVICE_TOKEN) throw error
                credentialStore.clear()
                realtime.stop()
                credentials = register(registration)
                try {
                    //重新注册了设备凭据后重新获取设备信息
                    loadCurrentDevice(credentials.deviceToken)
                } catch (retryError: ClanApiException) {
                    //重试还是发生错误，还是令牌无效的话不再重新注册。清空本地的设备凭据
                    if (retryError.businessCode == INVALID_DEVICE_TOKEN) {
                        credentialStore.clear()
                        realtime.stop()
                    }
                    //重试发生了非令牌无效的错误无法解决了
                    throw retryError
                }
            }
            //将获取到的设备信息保存到内存并返回设备信息
            mutableSelf.value = device
            //尽早建立实时连接：配对/控制事件依赖它，等用户点进「共享屏幕」再连会明显变慢。
            startRealtime()
            device
        }

    /**
     * 判断是否需要为了补挂 OAID 再做一次注册。
     *
     * 只在“当前 OAID 非空且与上次上报不同、且当前 ANDROID_ID 可用于安全匹配”时返回 true：
     * - ANDROID_ID 为空时，注册只能靠 OAID 命中；OAID 若已重置，服务端会新建档案。
     * - ANDROID_ID 已变化时，同样不能保证命中旧档案，宁可保留旧凭证。
     */
    private fun needsOaidEnrichment(
        credentials: DeviceCredentials,
        identifiers: DeviceIdentifiers,
    ): Boolean {
        val oaid = identifiers.oaidFingerprint ?: return false
        if (oaid == credentials.reportedOaidFingerprint) return false
        val androidId = identifiers.androidIdFingerprint ?: return false
        return credentials.reportedAndroidIdFingerprint == null ||
            credentials.reportedAndroidIdFingerprint == androidId
    }

    private suspend fun register(registration: DeviceRegistration): DeviceCredentials {
        // 已有凭据时不会走到这里；只有真正需要注册时，缺少设备标识才是错误。
        val identifiers = registration.identifiers
        if (identifiers.isEmpty()) {
            throw ClanApiException(null, null, "无法读取设备标识，无法完成注册")
        }
        //发起设备注册请求
        val response = try {
            safeApiCall {
                api.registerDevice(
                    RegisterDeviceRequest(
                        deviceName = registration.deviceName,
                        platform = "ANDROID",
                        model = registration.model,
                        androidVersion = registration.androidVersion,
                        oaidFingerprint = identifiers.oaidFingerprint,
                        androidIdFingerprint = identifiers.androidIdFingerprint,
                        // 旧服务端兼容字段；新服务端会校验它与 androidIdFingerprint 一致。
                        deviceFingerprint = identifiers.androidIdFingerprint,
                    )
                )
            }.requireData()
        } catch (error: ClanApiException) {
            if (error.businessCode == DEVICE_IDENTITY_CONFLICT) {
                throw ClanServiceException("设备标识冲突，请联系管理员处理", error)
            }
            throw error
        }
        if (response.deviceId.isBlank() || response.deviceToken.isBlank()) {
            throw ClanApiException(null, null, "注册响应缺少设备凭据")
        }
        return DeviceCredentials(
            deviceId = response.deviceId,
            deviceToken = response.deviceToken,
            reportedOaidFingerprint = identifiers.oaidFingerprint,
            reportedAndroidIdFingerprint = identifiers.androidIdFingerprint,
        ).also { credentialStore.save(it) }
    }

    /**
     * 获取指定的设备信息
     */
    private suspend fun loadCurrentDevice(token: String): Device = safeApiCall {
        api.getCurrentDevice("Bearer $token")
    }.requireData().toDeviceDomain()

    override suspend fun fetchDevices(): List<PairedDevice> =
        safeApiCall { api.listBindings(authorization()) }
            .requireData()
            .map { it.toPairedDevice() }

    override suspend fun findDevice(deviceId: String): Device? {
        self.value?.takeIf { it.id == deviceId }?.let { return it }
        return try {
            safeApiCall { api.getBinding(authorization(), deviceId) }
                .requireData()
                .toDevice()
        } catch (error: ClanApiException) {
            // 未绑定 / 已解绑对 App 而言就是“设备不存在”，不向 UI 抛 404。
            if (error.businessCode == BINDING_NOT_FOUND || error.businessCode == DEVICE_NOT_FOUND) null
            else throw error
        }
    }

    override suspend fun unbindDevice(deviceId: String) {
        try {
            safeApiCall { api.deleteBinding(authorization(), deviceId) }.requireSuccess()
        } catch (error: ClanApiException) {
            // 重复解绑按幂等成功处理，重复调用不会报错。
            if (error.businessCode != BINDING_NOT_FOUND) throw error
        }
    }

    override suspend fun updateDeviceName(deviceId: String, deviceName: String) {
        val name = deviceName.trim()
        if (name.isEmpty()) throw ClanServiceException("设备名称不能为空")
        try {
            safeApiCall {
                api.renameBinding(authorization(), deviceId, RenameDeviceRequest(deviceName = name))
            }.requireData()
        } catch (error: ClanApiException) {
            when {
                error.businessCode == BINDING_NOT_FOUND || error.businessCode == DEVICE_NOT_FOUND ->
                    throw ClanServiceException("设备不存在或已解绑", error)

                // 服务端还没有该接口(或网关未放行 PATCH)时给出可读提示, 而不是裸 404。
                error.httpStatus == 404 || error.httpStatus == 405 ->
                    throw ClanServiceException("当前服务端暂不支持修改设备名称", error)

                else -> throw error
            }
        }
    }

    private suspend fun deviceToken(): String =
        credentialStore.load()?.deviceToken
            ?: throw ClanApiException(null, null, "设备未注册")

    private suspend fun authorization(): String = "Bearer ${deviceToken()}"

    /**
     * 后台预热实时连接：不等待结果，失败交给 [WebSocketClient] 自己退避重连。
     * 取不到设备令牌时直接跳过，真正的认证失败会在 [ensureRealtime] 里暴露。
     */
    private suspend fun startRealtime() {
        val url = realtimeUrl ?: return
        val token = credentialStore.load()?.deviceToken ?: return
        realtime.start(url, token)
    }

    /**
     * 配对码校验要求双方都已在服务端在线，所以提交配对码前必须确认本端 AUTH 完成。
     * 客户端在后台自动重连，这里只等结果，并把失败原因翻译成可行动的提示。
     */
    private suspend fun ensureRealtime() {
        if (realtimeUrl == null) return
        startRealtime()
        var waited = 0L
        while (waited < REALTIME_CONNECT_TIMEOUT_MS) {
            if (realtime.state.value == WsState.Connected) return
            val failure = realtime.failure.value
            // 令牌失效/被限流：重试不会成功，直接告诉用户怎么恢复。
            if (failure is WsFailure.AuthRejected) {
                throw ClanApiException(null, null, "${failure.message}，请退出应用后重新打开")
            }
            delay(REALTIME_POLL_INTERVAL_MS.milliseconds)
            waited += REALTIME_POLL_INTERVAL_MS
        }
        val reason = realtime.failure.value?.message
        throw ClanApiException(null, null, reason?.let { "$it，请重试" } ?: "实时连接未就绪，请重试")
    }

    override suspend fun createPairingCode(): PairingCode {
        // 配对码是纯 REST 接口（服务端只落库），不要求本端 WebSocket 已就绪：
        // 这里只顺带预热连接，绝不因为实时连接慢/连不上而让「共享屏幕」显示不出配对码。
        startRealtime()
        val response = try {
            safeApiCall { api.createPairingCode(authorization()) }.requireData()
        } catch (error: ClanApiException) {
            throw deviceError(error)
        }
        if (response.pairingCode.isBlank()) throw ClanApiException(null, null, "配对码响应无效")
        val expiresAt = response.expiresAt.toEpochMillisOrNull()
            ?: throw ClanApiException(null, null, "配对码过期时间无效")
        return PairingCode(
            id = 0,
            code = response.pairingCode,
            deviceId = self.value?.id.orEmpty(),
            expiresAt = expiresAt,
            used = false,
            createdAt = System.currentTimeMillis(),
        )
    }

    override suspend fun submitPairingCode(code: String): String {
        ensureRealtime()
        val response = try {
            safeApiCall { api.verifyPairingCode(authorization(), PairingVerifyRequest(code)) }.requireData()
        } catch (error: ClanApiException) {
            throw pairingCodeError(error)
        }
        if (response.requestId.isBlank()) throw ClanApiException(null, null, "配对请求响应无效")
        return response.requestId
    }

    override suspend fun respondMatch(requestId: String, accept: Boolean) {
        try {
            val response = if (accept) {
                safeApiCall { api.acceptPairingRequest(authorization(), requestId) }
            } else {
                safeApiCall { api.rejectPairingRequest(authorization(), requestId) }
            }
            response.requireSuccess()
        } catch (error: ClanApiException) {
            throw pairingRequestError(error)
        }
    }

    override suspend fun cancelPairingRequest(requestId: String) {
        try {
            safeApiCall { api.cancelPairingRequest(authorization(), requestId) }.requireSuccess()
        } catch (error: ClanApiException) {
            // 已结束/已过期/已处理都视为取消成功，本地弹窗正常关闭。
            val code = error.businessCode
            if (code == null || code !in setOf(
                    PAIRING_REQUEST_NOT_FOUND,
                    PAIRING_REQUEST_EXPIRED,
                    PAIRING_REQUEST_ALREADY_HANDLED,
                )
            ) {
                throw error
            }
        }
    }

    /**
     * 设备身份类错误对用户没有可操作性，翻译成「重新打开应用」这类指引；
     * 应用重启后 [initializeSelf] 会用新令牌重新注册。
     */
    private fun deviceError(error: ClanApiException): Exception = when (error.businessCode) {
        INVALID_DEVICE_TOKEN ->
            ClanApiException(error.businessCode, error.httpStatus, "设备凭据已失效，请退出应用后重新打开", error)
        DEVICE_NOT_FOUND ->
            ClanApiException(error.businessCode, error.httpStatus, "设备已被服务端删除，请退出应用后重新打开", error)
        else -> error
    }

    private fun pairingCodeError(error: ClanApiException): Exception = when (error.businessCode) {
        PAIRING_CODE_INVALID, PAIRING_CODE_USED ->
            InvalidPairingCodeException("配对码错误，请重新输入")
        PAIRING_CODE_EXPIRED ->
            ExpiredPairingCodeException("配对码已过期，请重新获取")
        SELF_PAIRING ->
            InvalidPairingCodeException("不能与本机配对")
        PAIRING_REQUEST_ALREADY_EXISTS ->
            ClanServiceException("已有待处理的配对请求，请稍后重试")
        BINDING_ALREADY_EXISTS ->
            ClanServiceException("该设备已经绑定")
        DEVICE_OFFLINE ->
            DeviceOfflineException("对方或本机实时连接不在线，请稍后重试")
        RATE_LIMITED ->
            ClanServiceException("操作过于频繁，请稍后再试")
        else -> error
    }

    private fun pairingRequestError(error: ClanApiException): Exception = when (error.businessCode) {
        PAIRING_REQUEST_NOT_FOUND -> ClanServiceException("配对请求不存在")
        PAIRING_REQUEST_EXPIRED -> ExpiredPairingCodeException("配对请求已过期")
        PAIRING_REQUEST_ALREADY_HANDLED -> ClanServiceException("配对请求已处理")
        PAIRING_REQUEST_NOT_ALLOWED -> ClanServiceException("无权处理该配对请求")
        else -> error
    }

    override suspend fun sendControlRequest(device: Device): SessionInfo {
        ensureRealtime()
        val response = try {
            safeApiCall { api.createSession(authorization(), CreateSessionRequest(device.id)) }.requireData()
        } catch (error: ClanApiException) {
            throw sessionError(error)
        }
        val info = response.toSessionInfo()
        setActiveSession(ActiveSession(info, device, SessionRole.CONTROLLER))
        return info
    }

    override suspend fun respondControl(sessionId: String, accept: Boolean): SessionInfo {
        ensureRealtime()
        val response = try {
            safeApiCall {
                if (accept) api.acceptSession(authorization(), sessionId)
                else api.rejectSession(authorization(), sessionId)
            }.requireData()
        } catch (error: ClanApiException) {
            throw sessionError(error)
        }
        val info = response.toSessionInfo()
        if (accept) {
            val peer = pendingControlRequests.remove(sessionId)
                ?: runCatching { findDevice(info.controllerDeviceId) }.getOrNull()
            if (peer != null) {
                setActiveSession(ActiveSession(info, peer, SessionRole.CONTROLLED))
            }
        } else {
            pendingControlRequests.remove(sessionId)
            if (mutableActiveSession.value?.info?.sessionId == sessionId) {
                setActiveSession(null)
            }
            // 被控端拒绝会话：服务端已确认非活动态，删除待结束记录。
            pendingSessions.remove(sessionId)
        }
        return info
    }

    override suspend fun endSession(sessionId: String) {
        try {
            safeApiCall { api.endSession(authorization(), sessionId) }.requireSuccess()
            // 服务端已确认结束：删除待结束记录。网络错误不进这里，pending 保留待补发。
            pendingSessions.remove(sessionId)
        } catch (error: ClanApiException) {
            // 已结束/已过期按幂等成功处理；无权限和网络错误继续抛给 UI。
            if (error.businessCode != SESSION_NOT_FOUND && error.businessCode != SESSION_INVALID_STATE) throw error
            pendingSessions.remove(sessionId)
        } finally {
            pendingControlRequests.remove(sessionId)
            if (mutableActiveSession.value?.info?.sessionId == sessionId) {
                setActiveSession(null)
            }
            clearCallIfSession(sessionId)
        }
    }

    override suspend fun sendControl(sessionId: String, command: ControlCommand): String {
        val requestId = nextRequestId("ctl")
        sendRealtime(WsProtocol.controlMessage(sessionId, requestId, command))
        return requestId
    }

    override suspend fun sendControlResult(
        sessionId: String,
        requestId: String,
        ok: Boolean,
        reason: String?,
    ) {
        sendRealtime(WsProtocol.controlResultMessage(sessionId, requestId, ok, reason))
    }

    override suspend fun sendPermissionStatus(
        sessionId: String,
        screenCapture: Boolean,
        accessibility: Boolean,
    ) {
        sendRealtime(WsProtocol.permissionStatusMessage(sessionId, screenCapture, accessibility))
    }

    override suspend fun sendSessionConnected(sessionId: String) {
        sendRealtime(WsProtocol.sessionConnectedMessage(sessionId))
    }

    override suspend fun refreshActiveSession() {
        reconcileCurrentSession()
    }

    override suspend fun sendWebRtcOffer(sessionId: String, requestId: String, sdp: String) {
        sendRealtime(WsProtocol.webrtcOfferMessage(sessionId, requestId, sdp))
    }

    override suspend fun sendWebRtcAnswer(sessionId: String, requestId: String, sdp: String) {
        sendRealtime(WsProtocol.webrtcAnswerMessage(sessionId, requestId, sdp))
    }

    override suspend fun sendIceCandidate(sessionId: String, requestId: String, candidate: IceCandidate) {
        sendRealtime(WsProtocol.iceCandidateMessage(sessionId, requestId, candidate))
    }

    override suspend fun startCall(sessionId: String, peer: Device): String {
        val requestId = nextRequestId("call")
        // 本端在同一会话上重新发起通话，说明上一轮呼叫已结束：此前暂存的拒绝帧已失效，
        // 必须在发送新帧前丢弃，避免重连补发时把过期的 CALL_REJECT 发回服务端。
        pendingCallRejects.removeIf { it.sessionId == sessionId }
        // 先写入本地 Requesting，再发 WS 帧：避免 CALL_RINGING / CALL_REJECT / ERROR 先于赋值到达而被丢弃。
        mutableActiveCall.value = ActiveCall(
            callId = requestId,
            sessionId = sessionId,
            peer = peer,
            isInitiator = true,
            phase = CallPhase.Requesting,
            clientRequestId = requestId,
        )
        try {
            sendRealtime(WsProtocol.callRequestMessage(sessionId, requestId))
        } catch (error: Throwable) {
            clearActiveCall(requestId)
            throw error
        }
        return requestId
    }

    override suspend fun respondCall(sessionId: String, callId: String, accept: Boolean, reason: String?) {
        val frame = if (accept) {
            WsProtocol.callAcceptMessage(sessionId, callId)
        } else {
            WsProtocol.callRejectMessage(sessionId, callId, reason)
        }
        // 先收敛本地弹窗，再发信令：实时连接断开时拒绝按钮仍必须立即生效。
        val current = mutableActiveCall.value
        if (current?.callId == callId) {
            mutableActiveCall.value = if (accept) current.copy(phase = CallPhase.Negotiating) else null
        }
        if (accept) {
            sendRealtime(frame)
            return
        }
        if (!realtime.send(frame)) {
            pendingCallRejects.removeIf { it.sessionId == sessionId }
            pendingCallRejects.add(
                PendingCallReject(
                    sessionId = sessionId,
                    callId = callId,
                    frame = frame,
                    expiresAtMs = System.currentTimeMillis() + PENDING_CALL_REJECT_TTL_MS,
                ),
            )
            throw ClanServiceException("实时连接未就绪，已暂存拒绝指令并关闭通话界面")
        }
    }

    override suspend fun endCall(sessionId: String, callId: String) {
        clearActiveCall(callId)
        sendRealtime(WsProtocol.callEndMessage(sessionId, callId))
    }

    override suspend fun cancelCall(sessionId: String, callId: String) {
        // callId 在 CALL_RINGING 到达后才是服务端 ULID；若还是临时值服务端会按
        // sessionId 兜底。本地无论如何立即清掉弹窗，传 null 忽略 ID 校验。
        clearActiveCall(null)
        sendRealtime(WsProtocol.callCancelMessage(sessionId, callId))
    }

    override suspend fun setCallMuted(sessionId: String, callId: String, muted: Boolean) {
        sendRealtime(WsProtocol.callMuteMessage(sessionId, callId, muted))
        setCallLocalMuted(callId, muted)
    }

    override fun markCallActive(callId: String) {
        val current = mutableActiveCall.value
        if (current?.callId == callId && current.phase == CallPhase.Negotiating) {
            mutableActiveCall.value = current.copy(phase = CallPhase.Active)
        }
    }

    override fun setCallLocalMuted(callId: String, muted: Boolean) {
        val current = mutableActiveCall.value
        if (current?.callId == callId) {
            mutableActiveCall.value = current.copy(localMuted = muted)
        }
    }

    override fun clearActiveCall(callId: String?) {
        val current = mutableActiveCall.value ?: return
        if (callId == null || current.callId == callId) mutableActiveCall.value = null
    }

    override fun updateLocalPermissions(screenCapture: Boolean, accessibility: Boolean) {
        mutableLocalPermissions.value = LocalPermissions(screenCapture, accessibility)
    }

    private fun sendRealtime(message: String) {
        if (!realtime.send(message)) throw ClanServiceException("实时连接未就绪，请稍后重试")
    }

    private fun nextRequestId(prefix: String): String =
        "${prefix}_${System.currentTimeMillis()}_${requestSequence.incrementAndGet()}"

    /** 把 P4 事件同步到 activeSession，再把事件广播给 UI。 */
    private suspend fun applySessionEvent(event: RemoteEvent) {
        when (event) {
            is RemoteEvent.RealtimeReady -> {
                reconcileActiveSession()
                flushPendingCallRejects()
            }

            is RemoteEvent.ControlRequest -> pendingControlRequests[event.sessionId] = event.controller

            is RemoteEvent.SessionStarted -> {
                val current = mutableActiveSession.value
                if (current != null && current.info.sessionId == event.sessionId) {
                    // 重放/迟到的 SESSION_STARTED 不得把已确认的 CONNECTED 回退成 CONNECTING。
                    if (current.info.status == SessionStatus.CONNECTED) return
                    setActiveSession(
                        current.copy(
                            info = current.info.copy(
                                status = current.info.status.applySessionStarted(),
                                connectExpiresAt = event.connectExpiresAt ?: current.info.connectExpiresAt,
                            ),
                        ),
                    )
                } else {
                    ensureActiveSession(event.sessionId, SessionStatus.CONNECTING, event.connectExpiresAt)
                }
            }

            is RemoteEvent.SessionConnected -> {
                // 已判定终态后迟到的重放帧不得复活会话（服务端缓存清理与 ACK 之间存在窗口）。
                if (emittedSessionEnds.containsKey(event.sessionId)) return
                val current = mutableActiveSession.value
                if (current != null && current.info.sessionId == event.sessionId) {
                    setActiveSession(
                        current.copy(
                            info = current.info.copy(
                                status = SessionStatus.CONNECTED,
                                connectedAt = event.connectedAt ?: current.info.connectedAt,
                            ),
                        ),
                    )
                } else {
                    ensureActiveSession(event.sessionId, SessionStatus.CONNECTED, connectedAt = event.connectedAt)
                }
            }

            is RemoteEvent.SessionEnded -> {
                pendingControlRequests.remove(event.sessionId)
                if (mutableActiveSession.value?.info?.sessionId == event.sessionId) {
                    setActiveSession(null)
                }
                // 服务端推送会话结束：确认终态，删除待结束记录。
                pendingSessions.remove(event.sessionId)
                pendingCallRejects.removeIf { it.sessionId == event.sessionId }
                clearCallIfSession(event.sessionId)
            }

            is RemoteEvent.CallRequest -> {
                pendingCallRejects.removeIf { it.sessionId == event.sessionId && it.callId == event.callId }
                if (mutableActiveCall.value != null) return
                mutableActiveCall.value = ActiveCall(
                    callId = event.callId,
                    sessionId = event.sessionId,
                    peer = event.caller,
                    isInitiator = false,
                    phase = CallPhase.Ringing,
                    expiresAt = event.expiresAt,
                )
            }

            is RemoteEvent.CallRinging -> {
                val current = mutableActiveCall.value
                if (current?.sessionId == event.sessionId && current.isInitiator &&
                    current.phase == CallPhase.Requesting
                ) {
                    mutableActiveCall.value = current.copy(
                        callId = event.callId,
                        expiresAt = event.expiresAt ?: current.expiresAt,
                    )
                }
            }

            is RemoteEvent.CallAccepted -> {
                val current = mutableActiveCall.value ?: return
                if (current.sessionId != event.sessionId) return
                if (current.isInitiator && current.phase == CallPhase.Requesting) {
                    // 发起时还不知道服务端分配的 callId，收到接听事件后替换临时 ID。
                    mutableActiveCall.value = current.copy(callId = event.callId, phase = CallPhase.Negotiating)
                } else if (current.callId == event.callId) {
                    mutableActiveCall.value = current.copy(phase = CallPhase.Negotiating)
                }
            }

            is RemoteEvent.CallMuteChanged -> {
                val current = mutableActiveCall.value
                if (current?.callId == event.callId) {
                    mutableActiveCall.value = current.copy(remoteMuted = event.muted)
                }
            }

            is RemoteEvent.CallRejected  -> finishRemoteCallByAny(event.callId, event.sessionId)
            is RemoteEvent.CallCancelled -> finishRemoteCallByAny(event.callId, event.sessionId)
            is RemoteEvent.CallTimeout   -> finishRemoteCallByAny(event.callId, event.sessionId)
            is RemoteEvent.CallEnded     -> finishRemoteCallByAny(event.callId, event.sessionId)

            is RemoteEvent.ControlResult -> {
                if (event.result != RemoteEvent.SessionRequestResult.ACCEPTED) {
                    pendingControlRequests.remove(event.sessionId)
                    if (mutableActiveSession.value?.info?.sessionId == event.sessionId) {
                        setActiveSession(null)
                    }
                    pendingSessions.remove(event.sessionId)
                    pendingCallRejects.removeIf { it.sessionId == event.sessionId }
                    clearCallIfSession(event.sessionId)
                }
            }

            is RemoteEvent.SessionError -> {
                val current = mutableActiveCall.value
                if (current != null && resolveCallError(event, current).shouldConclude) {
                    mutableActiveCall.value = null
                }
            }

            else -> Unit
        }
    }

    private fun flushPendingCallRejects() {
        val now = System.currentTimeMillis()
        val iterator = pendingCallRejects.iterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            if (pending.expiresAtMs <= now) {
                iterator.remove()
                continue
            }
            if (realtime.send(pending.frame)) {
                iterator.remove()
            }
        }
    }

    private fun clearCallIfSession(sessionId: String) {
        if (mutableActiveCall.value?.sessionId == sessionId) mutableActiveCall.value = null
    }

    /**
     * 终态事件（Rejected/Cancelled/Timeout/Ended）的统一清理入口。
     * 兼容两种情形：
     *   1. CALL_RINGING 已到达 → activeCall.callId 已替换为服务端 ULID，callId 精确匹配；
     *   2. CALL_RINGING 尚未到达 → activeCall.callId 仍是本地临时 ID，
     *      改用 sessionId + isInitiator + Requesting 阶段做兜底匹配。
     */
    private fun finishRemoteCallByAny(callId: String, sessionId: String) {
        val current = mutableActiveCall.value ?: return
        val matches = current.callId == callId ||
            (current.sessionId == sessionId && current.isInitiator &&
                current.phase == CallPhase.Requesting)
        if (matches) mutableActiveCall.value = null
    }

    /**
     * 重连后主动对账：断线期间可能已 CONNECTED / ENDED / FAILED，服务端不重放事件，
     * 只能按 sessionId 重新查询。冷启动时 activeSession 为 null 也要扫描待结束队列，
     * 补发上次进程遗留的 endSession。
     */
    private suspend fun reconcileActiveSession() {
        reconcileCurrentSession()
        // 无论有无活动会话都补发待结束队列（覆盖冷启动 activeSession==null 的盲区）。
        drainPendingEnds()
    }

    /**
     * 按 sessionId 主动对账当前会话终态。WS 的 SESSION_ENDED 不进旧版服务端重放缓存，
     * 一方离线/服务端重启时可能永久丢失；这里发现终态后立即广播 [RemoteEvent.SessionEnded]，
     * 让被控端第一时间撤掉"正在被控制"横幅、停止采集并释放通话。
     */
    private suspend fun reconcileCurrentSession() {
        val current = mutableActiveSession.value ?: return
        val response = runCatching {
            safeApiCall { api.getSession(authorization(), current.info.sessionId) }.requireData()
        }.getOrNull() ?: return
        val info = response.toSessionInfo()
        if (info.status.isActive) {
            if (info.status != current.info.status) setActiveSession(current.copy(info = info))
            reconcileCurrentCall(info.sessionId, response.call)
            return
        }
        // 对账期间会话可能已被 WS 事件清掉，避免重复清理与重复广播。
        if (mutableActiveSession.value?.info?.sessionId != info.sessionId) return
        val emitEnded = shouldEmitSessionEnd(info.sessionId)
        setActiveSession(null)
        pendingSessions.remove(info.sessionId)
        clearCallIfSession(info.sessionId)
        if (emitEnded) {
            mutableEvents.emit(
                RemoteEvent.SessionEnded(
                    sessionId = info.sessionId,
                    reason = info.failureReason ?: "ENDED",
                    failed = info.status == SessionStatus.FAILED,
                ),
            )
        }
    }

    /**
     * 按服务端会话快照对账当前通话：当 WS 终态帧（如 CALL_REJECT/CALL_TIMEOUT）因半开或弱网丢失时，
     * 通过每 2 秒的 REST 对账收敛本地状态并广播对应事件给 CallManager。
     */
    private suspend fun reconcileCurrentCall(sessionId: String, serverCall: SessionCallResponse?) {
        val currentCall = mutableActiveCall.value ?: return
        if (currentCall.sessionId != sessionId) return
        if (serverCall == null) {
            if (currentCall.callId != currentCall.clientRequestId &&
                mutableActiveCall.compareAndSet(currentCall, null)
            ) {
                mutableEvents.emit(RemoteEvent.CallEnded(currentCall.callId, sessionId, "ENDED"))
            }
            return
        }
        val matchesCall = serverCall.callId == currentCall.callId ||
            (currentCall.isInitiator && currentCall.phase == CallPhase.Requesting)
        if (!matchesCall) return

        when (serverCall.status) {
            "RINGING" -> {
                if (currentCall.isInitiator &&
                    currentCall.phase == CallPhase.Requesting &&
                    currentCall.callId != serverCall.callId
                ) {
                    mutableActiveCall.compareAndSet(
                        currentCall,
                        currentCall.copy(callId = serverCall.callId),
                    )
                }
            }

            "REJECTED" -> {
                if (mutableActiveCall.compareAndSet(currentCall, null)) {
                    mutableEvents.emit(
                        RemoteEvent.CallRejected(serverCall.callId, sessionId, serverCall.reason),
                    )
                }
            }

            "CANCELLED" -> {
                if (mutableActiveCall.compareAndSet(currentCall, null)) {
                    mutableEvents.emit(
                        RemoteEvent.CallCancelled(serverCall.callId, sessionId, serverCall.reason),
                    )
                }
            }

            "TIMEOUT" -> {
                if (mutableActiveCall.compareAndSet(currentCall, null)) {
                    mutableEvents.emit(
                        RemoteEvent.CallTimeout(serverCall.callId, sessionId, serverCall.reason),
                    )
                }
            }

            "ENDED" -> {
                if (mutableActiveCall.compareAndSet(currentCall, null)) {
                    mutableEvents.emit(
                        RemoteEvent.CallEnded(serverCall.callId, sessionId, serverCall.reason),
                    )
                }
            }
        }
    }

    /**
     * 扫描待结束会话：跳过本进程仍合法进行中的会话，按服务端状态决定"删除记录"或
     * "补发 endSession"。失败递增重试次数；超过年龄/次数上限丢弃，依赖服务端超时兜底。
     */
    override suspend fun drainPendingEnds() {
        if (!draining.compareAndSet(false, true)) return
        try {
            val liveId = mutableActiveSession.value?.info?.sessionId
            val now = System.currentTimeMillis()
            pendingSessions.all()
                .filter { it.sessionId != liveId }
                .forEach { item ->
                    if (item.attempts >= MAX_END_ATTEMPTS ||
                        now - item.enqueuedAtMs > MAX_PENDING_AGE_MS
                    ) {
                        pendingSessions.remove(item.sessionId)
                        return@forEach
                    }
                    runCatching {
                        val response = safeApiCall {
                            api.getSession(authorization(), item.sessionId)
                        }.requireData()
                        if (!response.toSessionInfo().status.isActive) {
                            pendingSessions.remove(item.sessionId)
                        } else {
                            endSession(item.sessionId)
                        }
                    }.onFailure {
                        pendingSessions.bumpAttempt(item.sessionId)
                        Log.w(TAG, "drain pending end failed session=${item.sessionId}: ${it.message}")
                    }
                }
        } finally {
            draining.set(false)
        }
    }

    /**
     * 事件先于 REST 响应到达（或进程内 activeSession 丢失）时的兜底：
     * 按 sessionId 查询服务端会话，用本机 id 判断角色，再解析对端绑定。
     */
    private suspend fun ensureActiveSession(
        sessionId: String,
        status: SessionStatus,
        connectExpiresAt: Long? = null,
        connectedAt: Long? = null,
    ) {
        if (mutableActiveSession.value?.info?.sessionId == sessionId) return
        val selfId = self.value?.id ?: return
        val response = runCatching {
            safeApiCall { api.getSession(authorization(), sessionId) }.requireData()
        }.getOrNull() ?: return
        val info = response.toSessionInfo(
            statusOverride = status,
            connectExpiresAtOverride = connectExpiresAt,
            connectedAtOverride = connectedAt,
        )
        val peerId = info.peerId(selfId) ?: return
        val peer = runCatching { findDevice(peerId) }.getOrNull() ?: return
        val role = if (info.controllerDeviceId == selfId) SessionRole.CONTROLLER else SessionRole.CONTROLLED
        if (mutableActiveSession.value == null) {
            setActiveSession(ActiveSession(info, peer, role))
        }
    }

    private fun SessionResponse.toSessionInfo(
        statusOverride: SessionStatus? = null,
        connectExpiresAtOverride: Long? = null,
        connectedAtOverride: Long? = null,
    ) = SessionInfo(
        sessionId = sessionId,
        controllerDeviceId = controllerDeviceId,
        controlledDeviceId = controlledDeviceId,
        status = statusOverride ?: SessionStatus.fromWire(status) ?: SessionStatus.FAILED,
        expiresAt = expiresAt.toEpochMillisOrNull(),
        createdAt = createdAt.toEpochMillisOrNull(),
        acceptedAt = acceptedAt.toEpochMillisOrNull(),
        connectExpiresAt = connectExpiresAtOverride ?: connectExpiresAt.toEpochMillisOrNull(),
        connectedAt = connectedAtOverride ?: connectedAt.toEpochMillisOrNull(),
        rejectedAt = rejectedAt.toEpochMillisOrNull(),
        endedAt = endedAt.toEpochMillisOrNull(),
        failedAt = failedAt.toEpochMillisOrNull(),
        failureReason = failureReason,
    )

    private fun sessionError(error: ClanApiException): Exception = when (error.businessCode) {
        SESSION_NOT_FOUND -> ClanServiceException("会话不存在或已结束", error)
        SESSION_INVALID_STATE -> ClanServiceException("会话状态已变化，请重试", error)
        SESSION_NOT_ALLOWED -> ClanServiceException("无权操作该会话", error)
        SESSION_CONFLICT -> ClanServiceException("已有进行中的会话", error)
        DEVICES_NOT_BOUND -> ClanServiceException("设备未绑定，无法发起控制", error)
        SESSION_REQUEST_EXPIRED, SESSION_CONNECT_TIMEOUT -> ClanServiceException("控制请求已过期", error)
        DEVICE_OFFLINE -> DeviceOfflineException("对方或本机实时连接不在线，请稍后重试")
        RATE_LIMITED -> ClanServiceException("操作过于频繁，请稍后再试", error)
        else -> error
    }

    override fun close() {
        realtime.stop()
        scope.cancel()
    }

    private fun DeviceResponse.toDeviceDomain() = Device(
        id = deviceId,
        deviceName = deviceName,
        platform = platform,
        model = model.orEmpty(),
        androidVersion = androidVersion,
        lastOnlineAt = lastSeenAt.toEpochMillisOrNull(),
        createdAt = createdAt.toEpochMillisOrNull(),
    )

    private fun BindingResponse.toDevice() = Device(
        id = deviceId,
        deviceName = deviceName,
        platform = platform,
        model = model.orEmpty(),
        androidVersion = androidVersion,
        lastOnlineAt = lastSeenAt.toEpochMillisOrNull(),
        createdAt = createdAt.toEpochMillisOrNull(),
    )

    private fun BindingResponse.toPairedDevice() = PairedDevice(toDevice(), online)

    private fun String?.toEpochMillisOrNull(): Long? =
        this?.let { value -> runCatching { Instant.parse(value).toEpochMilli() }.getOrNull() }

    /**
     * 校验 HTTP 状态与业务码，返回完整信封。
     */
    private fun <T> Response<ApiEnvelope<T>>.requireEnvelope(): ApiEnvelope<T> {
        //响应失败
        if (!isSuccessful) {
            val parsed = errorBody()?.string()?.let { body ->
                try {
                    json.decodeFromString<ApiEnvelope<JsonElement>>(body)
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            throw ClanApiException(
                parsed?.code,
                code(),
                failureMessage(code(), parsed?.code, parsed?.message)
            )
        }
        //处理响应成功
        //1.判断响应体是否存在
        val envelope = body() ?: throw ClanApiException(null, code(), "服务响应为空")
        //2.判断响应码是否成功
        if (envelope.code != SUCCESS) throw ClanApiException(
            envelope.code,
            code(),
            failureMessage(code(), envelope.code, envelope.message)
        )
        return envelope
    }

    /**
     * 服务端 5xx 只返回英文的 "Internal server error"，对用户没有任何指引，
     * 统一翻译成中文提示；其余情况保留服务端文案，便于定位业务错误。
     */
    private fun failureMessage(httpStatus: Int, businessCode: Int?, serverMessage: String?): String = when {
        httpStatus >= 500 || businessCode == INTERNAL_ERROR -> "服务端内部异常（500），请稍后重试"
        !serverMessage.isNullOrBlank() -> serverMessage
        else -> "服务请求失败 ($httpStatus)"
    }

    /**
     * 处理响应的数据；DELETE 等无 data 的接口使用 [requireSuccess]。
     */
    private fun <T> Response<ApiEnvelope<T>>.requireData(): T {
        val envelope = requireEnvelope()
        return envelope.data ?: throw ClanApiException(envelope.code, code(), "服务响应缺少数据")
    }

    private fun <T> Response<ApiEnvelope<T>>.requireSuccess() {
        requireEnvelope()
    }

    /**
     * 处理传入的请求遇到的异常
     * 若请求正常会将结果原封不动返回
     */
    private suspend fun <T> safeApiCall(call: suspend () -> T): T = try {
        call()
    } catch (error: ClanServiceException) {
        throw error
    } catch (error: SerializationException) {
        throw ClanApiException(null, null, "服务响应格式错误", error)
    } catch (error: IOException) {
        throw ClanApiException(null, null, "无法连接服务端", error)
    } catch (error: RuntimeException) {
        throw ClanApiException(null, null, "服务请求失败", error)
    }

    companion object {
        private const val TAG = "ClanRepository"

        /** 待结束队列：超过 24 小时或重试 5 次后丢弃，依赖服务端超时兜底。 */
        private const val MAX_PENDING_AGE_MS = 24L * 60 * 60 * 1000
        private const val MAX_END_ATTEMPTS = 5

        /** 活动会话终态对账间隔；相对服务端 30 秒离线宽限属于近实时收敛。 */
        private const val SESSION_RECONCILE_INTERVAL_MS = 5_000L

        /** 建立阶段（REQUESTING/CONNECTING）加速对账，覆盖 SESSION_CONNECTED 丢失的窗口。 */
        private const val SESSION_RECONCILE_FAST_INTERVAL_MS = 2_000L
        private const val SESSION_END_DEDUP_TTL_MS = 10 * 60 * 1_000L
        private const val PENDING_CALL_REJECT_TTL_MS = 30_000L

        /** 建立阶段/终态会话事件的服务端重放 requestId 前缀；用于区分无可确认缓存的普通帧。 */
        private const val SESSION_EVENT_REQUEST_PREFIX = "session_evt_"

        private const val SUCCESS = 0
        private const val INTERNAL_ERROR = 50001
        private const val INVALID_DEVICE_TOKEN = 40002
        private const val DEVICE_NOT_FOUND = 40003
        private const val DEVICE_OFFLINE = 40004
        private const val RATE_LIMITED = 40005
        private const val DEVICE_IDENTITY_CONFLICT = 40006
        private const val PAIRING_CODE_INVALID = 40101
        private const val PAIRING_CODE_EXPIRED = 40102
        private const val PAIRING_CODE_USED = 40103
        private const val SELF_PAIRING = 40104
        private const val PAIRING_REQUEST_NOT_FOUND = 40105
        private const val PAIRING_REQUEST_EXPIRED = 40106
        private const val PAIRING_REQUEST_ALREADY_HANDLED = 40107
        private const val PAIRING_REQUEST_NOT_ALLOWED = 40108
        private const val PAIRING_REQUEST_ALREADY_EXISTS = 40109
        private const val BINDING_NOT_FOUND = 40201
        private const val BINDING_ALREADY_EXISTS = 40202
        private const val SESSION_NOT_FOUND = 40301
        private const val SESSION_INVALID_STATE = 40302
        private const val SESSION_NOT_ALLOWED = 40303
        private const val SESSION_CONFLICT = 40304
        private const val DEVICES_NOT_BOUND = 40305
        private const val SESSION_REQUEST_EXPIRED = 40306
        private const val SESSION_CONNECT_TIMEOUT = 40308

        /** 提交配对码前等待实时连接认证完成的上限。 */
        private const val REALTIME_CONNECT_TIMEOUT_MS = 15_000L
        private const val REALTIME_POLL_INTERVAL_MS = 100L
        val defaultJson: Json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        fun create(
            baseUrl: String,
            credentialStore: DeviceCredentialStore,
            realtime: WebSocketClient = OkHttpWebSocketClient(),
            pendingSessions: PendingSessionStore = PendingSessionStore.noOp(),
        ): RealClanRepository {
            val retrofit = Retrofit.Builder()
                .baseUrl(baseUrl)
                .addConverterFactory(defaultJson.asConverterFactory("application/json".toMediaType()))
                .build()
            return RealClanRepository(
                api = retrofit.create(ClanApi::class.java),
                credentialStore = credentialStore,
                realtime = realtime,
                realtimeUrl = WsProtocol.toWebSocketUrl(baseUrl),
                pendingSessions = pendingSessions,
            )
        }
    }
}
