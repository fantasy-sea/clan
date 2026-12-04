package com.fantaysea.clan.media

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.fantaysea.clan.data.model.IceCandidate as RemoteIceCandidate
import com.fantaysea.clan.data.model.SessionRole
import com.fantaysea.clan.data.model.SessionStatus
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.RemoteEvent
import com.fantaysea.clan.service.ControlSessionService
import com.fantaysea.clan.service.ScreenCaptureService
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate as NativeIceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/** 媒体链路状态；UI 用它展示连接进度与失败原因。 */
sealed interface WebRtcState {
    data object Idle : WebRtcState

    /** 受控端等待前台服务/采集就绪；控制端准备 PeerConnection。 */
    data object Preparing : WebRtcState

    /** offer/answer/ICE 交换中。 */
    data object Negotiating : WebRtcState

    data object Connected : WebRtcState

    /** PeerConnection 进入 DISCONNECTED，等待自动恢复。 */
    data object Reconnecting : WebRtcState

    data class Failed(val reason: String) : WebRtcState
}

/** 语音通话的媒体层状态；与视频链路 [WebRtcState] 独立。 */
sealed interface CallAudioState {
    data object Idle : CallAudioState
    data object Negotiating : CallAudioState
    data class Active(val localMuted: Boolean = false, val remoteMuted: Boolean = false) : CallAudioState
}

/** 远端视频帧尺寸，供控制端计算等比显示区域。 */
data class RemoteVideoSize(val width: Int, val height: Int)

enum class WebRtcStartResult {
    STARTED,
    ALREADY_STARTED,
    NEEDS_CAPTURE_CONSENT,
    UNAVAILABLE,
}

/**
 * 应用级 WebRTC 媒体管理器。
 *
 * 职责：
 * - 按服务端契约建立单条视频 PeerConnection：控制端发 offer，被控端回 answer；
 * - 被控端用 MediaProjection 采集屏幕，前台服务保证 Android 14+ 的投影生命周期；
 * - 收发 SDP/ICE（通过 [ClanRepository] 的 `/ws` 信令），在 PeerConnection 就绪前按
 *   sessionId 缓冲信令；
 * - 控制端把远端视频轨绑定到 [SurfaceViewRenderer]，并按首帧更新画面尺寸。
 *
 * 线程模型：所有 org.webrtc 对象只在单线程 [webRtcExecutor] 上创建/操作/销毁；
 * 渲染器的 init/release 固定主线程；状态通过 [StateFlow] 暴露。
 *
 * 同一时间只支持一条媒体会话；会话结束/失败后必须重新 start。
 */
class WebRtcManager(
    context: Context,
    private val repository: ClanRepository,
    private val screenCapture: ScreenCaptureManager,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val webRtcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ClanWebRtc").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initLock = Any()
    private val sessionLock = Any()

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var initializationAttempted = false

    private var currentSession: MediaSession? = null
    private val requestSequence = AtomicLong()
    private val signalBuffer = WebRtcSignalBuffer()
    private val displayManager =
        appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    /** 模拟器判定：stats 缺 hardware 字段时作为软编兜底依据。 */
    private val isEmulator: Boolean by lazy {
        val fingerprint = Build.FINGERPRINT
        val model = Build.MODEL
        val hardware = Build.HARDWARE
        fingerprint.startsWith("generic") ||
            fingerprint.contains("emulator", ignoreCase = true) ||
            model.contains("Emulator", ignoreCase = true) ||
            model.contains("Android SDK built for", ignoreCase = true) ||
            hardware.contains("goldfish", ignoreCase = true) ||
            hardware.contains("ranchu", ignoreCase = true)
    }

    private val _state = MutableStateFlow<WebRtcState>(WebRtcState.Idle)
    val state: StateFlow<WebRtcState> = _state.asStateFlow()

    private val _remoteVideoSize = MutableStateFlow<RemoteVideoSize?>(null)
    val remoteVideoSize: StateFlow<RemoteVideoSize?> = _remoteVideoSize.asStateFlow()

    /** 本端延迟快照；供 adb 日志与会话页网络指标展示使用，不参与业务逻辑。 */
    private val _statsSnapshot = MutableStateFlow(WebRtcStatsProbe.StatsSnapshot())
    val statsSnapshot: StateFlow<WebRtcStatsProbe.StatsSnapshot> = _statsSnapshot.asStateFlow()

    /** 对端上报的网络指标；由 DataChannel 每 2 秒刷新，断线或超时后清空。 */
    private val _peerStats = MutableStateFlow<PeerNetworkStats?>(null)
    internal val peerStats: StateFlow<PeerNetworkStats?> = _peerStats.asStateFlow()

    private val remoteVideoHealth = RemoteVideoHealthTracker()
    private val _remoteVideoState = MutableStateFlow<RemoteVideoState>(RemoteVideoState.Idle)

    /**
     * 控制端远端画面可用状态；UI 必须等它变成 [RemoteVideoState.Streaming] 才允许操作。
     * 被控端会话没有“接收画面”的概念，保持 [RemoteVideoState.Idle]。
     */
    val remoteVideoState: StateFlow<RemoteVideoState> = _remoteVideoState.asStateFlow()

    private val _callAudioState = MutableStateFlow<CallAudioState>(CallAudioState.Idle)
    val callAudioState: StateFlow<CallAudioState> = _callAudioState.asStateFlow()

    /** 只在主线程访问；[disposePeer] 会通过 volatile 读取后移除 sink。 */
    @Volatile
    private var renderer: SurfaceViewRenderer? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            webRtcExecutor.execute { updateControlledCaptureSize() }
        }
    }

    init {
        observeRepository()
        startRemoteVideoHealthWatchdog()
    }

    /** 控制端会话页：创建 PeerConnection 并发 offer。 */
    fun startController(sessionId: String): WebRtcStartResult {
        if (!hasActiveSession(sessionId)) return WebRtcStartResult.UNAVAILABLE
        val existing = synchronized(sessionLock) { currentSession }
        if (existing != null &&
            existing.sessionId == sessionId &&
            existing.role == SessionRole.CONTROLLER &&
            !existing.closing
        ) {
            return WebRtcStartResult.ALREADY_STARTED
        }
        existing?.let { teardown(it, WebRtcState.Idle, endSession = false) }

        Log.i(TAG, "start controller session=$sessionId")
        val session = MediaSession(sessionId, SessionRole.CONTROLLER)
        synchronized(sessionLock) {
            val latest = currentSession
            if (latest != null && latest.sessionId == sessionId &&
                latest.role == SessionRole.CONTROLLER && !latest.closing
            ) {
                return WebRtcStartResult.ALREADY_STARTED
            }
            currentSession = session
        }
        _state.value = WebRtcState.Preparing
        _remoteVideoSize.value = null
        remoteVideoHealth.reset()
        _remoteVideoState.value = RemoteVideoState.WaitingFirstFrame
        armPrepareWatchdog(session)
        // 建立连接即启动控制端前台服务：App 后台仍保持通话与控制。
        try {
            requestControlFgs(sessionId)
        } catch (error: Exception) {
            Log.e(TAG, "start control foreground service failed", error)
            failSession(session, "无法启动远程控制服务")
        }
        webRtcExecutor.execute { beginController(session) }
        return WebRtcStartResult.STARTED
    }

    /**
     * 被控端会话页：先确认有可用的一次性投影授权，再启动 mediaProjection 前台服务。
     * 服务真正进入前台后，[onCaptureServiceStarted] 才会创建 MediaProjection 与 PeerConnection。
     */
    fun startControlled(sessionId: String): WebRtcStartResult {
        if (!hasActiveSession(sessionId)) return WebRtcStartResult.UNAVAILABLE
        val existing = synchronized(sessionLock) { currentSession }
        if (existing != null &&
            existing.sessionId == sessionId &&
            existing.role == SessionRole.CONTROLLED &&
            !existing.closing
        ) {
            return WebRtcStartResult.ALREADY_STARTED
        }
        // 必须先回收旧会话再检查授权：teardown 会执行采集/前台服务清理，
        // 若顺序反过来，第二会话刚拿到的一次性令牌可能被旧会话的清理误删。
        existing?.let { teardown(it, WebRtcState.Idle, endSession = false) }

        // 只认「待消费的一次性令牌」；Starting/Capturing 但 currentSession 已丢失时不能复用旧状态，
        // 否则会误以为仍有可用授权而静默不启动媒体。
        if (!screenCapture.hasPendingConsent()) {
            return WebRtcStartResult.NEEDS_CAPTURE_CONSENT
        }

        Log.i(TAG, "start controlled session=$sessionId")
        val session = MediaSession(sessionId, SessionRole.CONTROLLED)
        synchronized(sessionLock) {
            val latest = currentSession
            if (latest != null && latest.sessionId == sessionId &&
                latest.role == SessionRole.CONTROLLED && !latest.closing
            ) {
                return WebRtcStartResult.ALREADY_STARTED
            }
            currentSession = session
        }
        _state.value = WebRtcState.Preparing
        armPrepareWatchdog(session)
        _remoteVideoSize.value = null
        remoteVideoHealth.reset()
        _remoteVideoState.value = RemoteVideoState.Idle
        try {
            ScreenCaptureService.start(appContext, sessionId)
        } catch (error: Exception) {
            Log.e(TAG, "start screen capture service failed", error)
            failSession(session, "无法启动屏幕共享服务")
        }
        return WebRtcStartResult.STARTED
    }

    /**
     * 由 ScreenCaptureService 在 startForeground 成功后回调。
     * 返回 false 表示会话已被结束/替换，服务应立即 stopSelf，避免遗留前台通知。
     */
    internal fun onCaptureServiceStarted(sessionId: String): Boolean {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf {
                it.sessionId == sessionId && it.role == SessionRole.CONTROLLED && !it.closing
            }
        } ?: return false
        webRtcExecutor.execute { beginControlledCapture(session) }
        return true
    }

    /** 前台服务被系统回收/异常停止；主动 stop 时 currentSession 已清空，不会重复处理。 */
    internal fun onCaptureServiceDestroyed(sessionId: String, reason: String) {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf {
                it.sessionId == sessionId && it.role == SessionRole.CONTROLLED && !it.closing
            }
        } ?: return
        webRtcExecutor.execute { failSession(session, reason) }
    }

    // ── 控制端保活前台服务 ───────────────────────────────────

    /**
     * ControlSessionService 进入前台后回调。返回 false 表示会话已结束/被替换，
     * 服务应 stopSelf，避免遗留无主的前台通知。
     */
    internal fun onControlServiceStarted(sessionId: String): Boolean = synchronized(sessionLock) {
        currentSession?.let {
            it.sessionId == sessionId && it.role == SessionRole.CONTROLLER && !it.closing
        } ?: false
    }

    /** 控制服务启动失败或被系统回收；主动 stop 时 currentSession 已清空，不会重复处理。 */
    internal fun onControlServiceDestroyed(sessionId: String, reason: String) {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf {
                it.sessionId == sessionId && it.role == SessionRole.CONTROLLER && !it.closing
            }
        } ?: return
        webRtcExecutor.execute { failSession(session, reason) }
    }

    /** 建立连接时启动控制端前台服务（从前台 UI 触发，符合 Android 14+ 限制）。 */
    private fun requestControlFgs(sessionId: String) {
        ControlSessionService.start(appContext, sessionId)
    }

    /**
     * 向当前会话所在的前台服务请求切换麦克风类型：控制端切 ControlSessionService，
     * 被控端切 ScreenCaptureService。返回的 Deferred 由服务在切换成功/失败时完成；
     * 后台启动限制等同步异常也在此转成 false，调用方必须处理失败。
     */
    private fun requestCallAudioForegroundType(
        session: MediaSession,
        microphone: Boolean,
    ): CompletableDeferred<Boolean> = try {
        when (session.role) {
            SessionRole.CONTROLLER ->
                ControlSessionService.setCallAudioActive(appContext, session.sessionId, microphone)
            SessionRole.CONTROLLED ->
                ScreenCaptureService.setCallAudioActive(appContext, session.sessionId, microphone)
        }
    } catch (error: Exception) {
        Log.w(TAG, "update foreground audio type failed session=${session.sessionId}", error)
        CompletableDeferred<Boolean>().apply { complete(false) }
    }

    /** 接听路径使用：有界等待服务确认，避免 fire-and-forget 在切后台后静默失败。 */
    private suspend fun updateCallAudioForegroundType(sessionId: String, microphone: Boolean): Boolean {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf { it.sessionId == sessionId && !it.closing }
        } ?: return false
        val ok = withTimeoutOrNull(FGS_SWITCH_TIMEOUT_MS) {
            requestCallAudioForegroundType(session, microphone).await()
        } ?: false
        if (!isCurrent(session)) return false
        Log.i(TAG, "foreground audio type result session=$sessionId mic=$microphone ok=$ok")
        return ok
    }

    /**
     * 回前台 / 重连后的补偿：若通话仍在进行，重新确认麦克风前台类型。
     * 不阻塞调用方；成功与否只记日志，不重复改变通话状态。
     */
    fun ensureCallAudioForegroundType() {
        val session = synchronized(sessionLock) { currentSession?.takeIf { !it.closing } } ?: return
        if (_callAudioState.value == CallAudioState.Idle) return
        requestCallAudioForegroundType(session, microphone = true)
            .invokeOnCompletion { Log.i(TAG, "foreground audio type rechecked session=${session.sessionId}") }
    }

    /**
     * 控制端绑定渲染器；可早于 PeerConnection 创建，远端视频轨到达时会自动 addSink。
     *
     * VideoTrack 内部的 sink 表不是线程安全的，所有 addSink/removeSink 都投递到同一个
     * [webRtcExecutor]，保证与 attachRemoteTrack/disposePeer 串行。
     */
    fun bindRenderer(renderer: SurfaceViewRenderer) {
        this.renderer = renderer
        webRtcExecutor.execute {
            val track = synchronized(sessionLock) { currentSession?.peer?.remoteVideoTrack }
            if (track != null) {
                runCatching { track.addSink(renderer) }
            }
        }
    }

    /**
     * 解绑渲染器。用有界等待确保 removeSink 先于调用方 release() 完成，
     * 避免已释放的渲染器继续收到帧。
     */
    fun unbindRenderer(renderer: SurfaceViewRenderer) {
        if (this.renderer === renderer) this.renderer = null
        val removal = webRtcExecutor.submit(Runnable {
            val track = synchronized(sessionLock) { currentSession?.peer?.remoteVideoTrack }
            if (track != null) {
                runCatching { track.removeSink(renderer) }
            }
        })
        runCatching { removal.get(1, TimeUnit.SECONDS) }
    }

    /** 停止当前媒体会话（UI 主动结束/返回时调用；不负责调用 REST endSession）。 */
    fun stop() {
        val session = synchronized(sessionLock) { currentSession } ?: return
        teardown(session, WebRtcState.Idle, endSession = false)
    }

    /** 只停止指定会话，避免旧页面的延迟回调误停新会话。 */
    fun stopFor(sessionId: String) {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf { it.sessionId == sessionId }
        } ?: return
        teardown(session, WebRtcState.Idle, endSession = false)
    }

    /** 幂等初始化 PeerConnectionFactory / EglBase；首次可能阻塞约百毫秒。 */
    fun ensureInitialized() {
        ensureInitializedInternal()
    }

    /** 供渲染器 init 使用的共享 EGL context。 */
    val eglBaseContext: EglBase.Context
        get() {
            ensureInitializedInternal()
            return checkNotNull(eglBase) { "WebRTC EGL 未初始化" }.eglBaseContext
        }

    // ── 语音通话（复用同一条 PeerConnection） ─────────────────

    /** 判断当前设备在会话中是否为控制端（控制端统一承担 SDP Offer 创建）。 */
    fun isController(sessionId: String): Boolean = synchronized(sessionLock) {
        currentSession?.takeIf { it.sessionId == sessionId }?.role == SessionRole.CONTROLLER
    }

    /**
     * 在既有 PeerConnection 上追加双向音频轨。必须在会话已 CONNECTED 后调用。
     * 同步等待 webRtcExecutor：接听方需要确认轨已挂上才回 CALL_ACCEPT。
     */
    suspend fun prepareAudioForCall(sessionId: String): Boolean {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf { it.sessionId == sessionId && !it.closing }
        } ?: return false
        val attached = try {
            withContext(Dispatchers.Default) {
                webRtcExecutor.submit<Boolean> { attachLocalAudio(session) }
                    .get(2, TimeUnit.SECONDS)
            }
        } catch (error: Exception) {
            Log.w(TAG, "prepare audio failed session=$sessionId: ${error.message}")
            false
        }
        Log.i(TAG, "prepare audio session=$sessionId attached=$attached")
        if (!attached) return false
        // 必须在 CALL_ACCEPT 之前确认前台服务已带 microphone 类型，
        // 否则用户立刻切后台时后台启动限制会让切换失败且不再重试。
        val fgsReady = updateCallAudioForegroundType(sessionId, microphone = true)
        if (!fgsReady) Log.w(TAG, "prepare audio: foreground microphone type unconfirmed session=$sessionId")
        return fgsReady
    }

    /**
     * 控制端在收到 CALL_ACCEPT 后发起音频重协商。
     * offer 中保留原有视频 m-line，仅新增音频 m-line；被控端回 answer。
     */
    fun createAudioOffer(sessionId: String) {
        val session = synchronized(sessionLock) {
            currentSession?.takeIf { it.sessionId == sessionId && !it.closing }
        } ?: return
        webRtcExecutor.execute {
            val handle = session.peer
            if (handle == null || session.role != SessionRole.CONTROLLER) {
                Log.w(TAG, "create audio offer skipped session=$sessionId")
                return@execute
            }
            if (handle.audioTransceiver == null && !attachLocalAudio(session)) return@execute
            handle.audioOfferPending = true
            _callAudioState.value = CallAudioState.Negotiating
            Log.i(TAG, "create audio offer session=$sessionId")
            createOffer(session, handle)
        }
    }

    fun setLocalMuted(muted: Boolean) {
        webRtcExecutor.execute {
            val handle = synchronized(sessionLock) { currentSession?.peer } ?: return@execute
            handle.localMuted = muted
            handle.localAudioTrack?.setEnabled(!muted)
            val remoteMuted = handle.remoteMuted
            _callAudioState.value = CallAudioState.Active(muted, remoteMuted)
        }
    }

    fun setRemoteMuted(muted: Boolean) {
        webRtcExecutor.execute {
            val handle = synchronized(sessionLock) { currentSession?.peer } ?: return@execute
            handle.remoteMuted = muted
            val localMuted = handle.localMuted
            _callAudioState.value = CallAudioState.Active(localMuted, muted)
        }
    }

    /** 挂断只做本地静音，不移除 transceiver、不再协商；轨在会话结束时统一释放。 */
    fun endCallAudio() {
        webRtcExecutor.execute {
            val session = synchronized(sessionLock) { currentSession }
            val handle = session?.peer
            handle?.localAudioTrack?.setEnabled(false)
            handle?.remoteAudioTrack?.setEnabled(false)
            handle?.audioOfferPending = false
            _callAudioState.value = CallAudioState.Idle
            // 通话结束，前台服务切回 dataSync，避免非通话期间显示麦克风使用标识。
            // 此处在媒体线程，结果无需等待；失败由回前台/重连时的补偿重新确认。
            session?.let { activeSession ->
                requestCallAudioForegroundType(activeSession, microphone = false)
                    .invokeOnCompletion { Log.i(TAG, "foreground audio type reset session=${activeSession.sessionId}") }
            }
            Log.i(TAG, "call audio ended")
        }
    }

    private fun attachLocalAudio(session: MediaSession): Boolean {
        if (!isCurrent(session) || session.peer == null) return false
        val factory = peerConnectionFactory ?: return false
        val handle = session.peer ?: return false
        if (handle.audioTransceiver != null) {
            // 同一会话的第二次通话复用已有 transceiver；挂断时被禁用的轨必须重新启用。
            handle.localMuted = false
            handle.remoteMuted = false
            handle.localAudioTrack?.setEnabled(true)
            _callAudioState.value = CallAudioState.Negotiating
            return true
        }
        return try {
            val constraints = MediaConstraints().apply {
                with(mandatory) {
                    add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                }
            }
            val source: AudioSource = factory.createAudioSource(constraints)
            val track: AudioTrack = factory.createAudioTrack("clan-mic", source)
            track.setEnabled(true)
            handle.audioSource = source
            handle.localAudioTrack = track
            handle.audioTransceiver = handle.peerConnection.addTransceiver(
                track,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                    listOf("clan-audio"),
                ),
            )
            _callAudioState.value = CallAudioState.Negotiating
            true
        } catch (error: Throwable) {
            Log.e(TAG, "attach local audio failed", error)
            false
        }
    }

    // ── 初始化与 PeerConnection 创建 ──────────────────────────

    private fun ensureInitializedInternal() {
        synchronized(initLock) {
            if (peerConnectionFactory != null) return
            check(!initializationAttempted) { "WebRTC 初始化失败，无法重试" }
            initializationAttempted = true
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    // 低延迟 field trials（进程级，必须在 initialize 时注入）。
                    .setFieldTrials(WebRtcConfig.FIELD_TRIALS)
                    .createInitializationOptions(),
            )
            Log.i(TAG, "webrtc fieldTrials=${WebRtcConfig.FIELD_TRIALS}")
            val egl = EglBase.create()
            val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
            val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
            val factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()
            eglBase = egl
            peerConnectionFactory = factory
        }
    }

    private fun createPeer(session: MediaSession): PeerHandle {
        val factory = checkNotNull(peerConnectionFactory) { "WebRTC 未初始化" }
        val handle = PeerHandle(session)
        val iceServers = WebRtcConfig.iceServers
        Log.i(
            TAG,
            "create peer session=${session.sessionId} role=${session.role} iceServers=${iceServers.size}",
        )
        val configuration = PeerConnection.RTCConfiguration(iceServers).apply {
            // Java 包装层的默认值仍是 PLAN_B，必须显式切到 Unified Plan 才能用 transceiver。
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // 屏幕共享编码负载高：开启后 WebRTC 会降分辨率/帧率保时延，
            // 而不是把帧堆在编码队列里让画面持续滞后。低延迟 profile 关闭时保持旧行为。
            enableCpuOveruseDetection = WebRtcConfig.LOW_LATENCY_PROFILE
            // 预先生成候选，缩短建连时间；不参与稳态媒体链路。
            iceCandidatePoolSize = 2
            screencastMinBitrate = WebRtcConfig.MIN_VIDEO_BITRATE_BPS
        }
        val peerConnection = factory.createPeerConnection(configuration, createPeerObserver(session))
            ?: error("创建 PeerConnection 失败")
        handle.peerConnection = peerConnection
        return handle
    }

    private fun beginController(session: MediaSession) {
        if (!isCurrent(session)) return
        try {
            Log.i(TAG, "begin controller session=${session.sessionId}")
            ensureInitializedInternal()
            val handle = createPeer(session)
            session.peer = handle
            cancelPrepareWatchdog(session)
            handle.peerConnection.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
            // 必须在 createOffer 前创建数据通道，否则 application m-line 不会进入 offer。
            runCatching {
                handle.peerConnection.createDataChannel(
                    WebRtcConfig.PEER_STATS_CHANNEL_LABEL,
                    DataChannel.Init(),
                )
            }.getOrNull()?.let { channel ->
                handle.dataChannel = channel
                channel.registerObserver(createPeerStatsObserver(session, handle, channel))
            }
            // 必须在 createOffer 前设定 codec 偏好，否则 SDP m-line 顺序已定。
            applyPreferredCodecs(handle.peerConnection, SessionRole.CONTROLLER)
            synchronized(sessionLock) {
                if (currentSession === session && !session.closing) {
                    _state.value = WebRtcState.Negotiating
                }
            }
            createOffer(session, handle)
            drainBufferedSignals(session)
            Log.i(TAG, "controller media ready session=${session.sessionId}")
        } catch (error: Throwable) {
            Log.e(TAG, "begin controller failed", error)
            failSession(session, "无法建立视频连接")
        }
    }

    private fun beginControlledCapture(session: MediaSession) {
        if (!isCurrent(session) || session.peer != null) return
        Log.i(TAG, "begin controlled session=${session.sessionId}")
        val consent = screenCapture.takeConsent()
        if (consent == null) {
            failSession(session, "屏幕捕获授权已失效，请重新授权")
            return
        }
        try {
            ensureInitializedInternal()
            val factory = checkNotNull(peerConnectionFactory)
            val egl = checkNotNull(eglBase)
            val handle = createPeer(session)
            session.peer = handle
            cancelPrepareWatchdog(session)
            // 每个会话一个决策器：回升限额与稳定计时都按会话重置。
            val governor = CaptureQualityGovernor()
            handle.qualityGovernor = governor
            handle.qualityLongSide = governor.currentLongSide
            handle.qualityTargetFps = governor.currentTargetFps
            val (width, height) = captureSize(governor.currentLongSide)

            val capturer = ScreenCapturerAndroid(
                consent.resultData,
                createMediaProjectionCallback(session),
            )
            // 逐项登记已创建资源，任一步骤失败时 disposePeer 都能完整回收。
            handle.capturer = capturer
            val surfaceTextureHelper = checkNotNull(
                SurfaceTextureHelper.create("ClanScreenCapture", egl.eglBaseContext),
            ) { "无法创建屏幕采集纹理线程" }
            handle.surfaceTextureHelper = surfaceTextureHelper
            val videoSource = factory.createVideoSource(capturer.isScreencast)
            handle.videoSource = videoSource
            capturer.initialize(surfaceTextureHelper, appContext, videoSource.capturerObserver)
            val videoTrack = factory.createVideoTrack("clan-screen", videoSource)
            handle.localVideoTrack = videoTrack
            handle.captureWidth = width
            handle.captureHeight = height

            handle.peerConnection.addTrack(videoTrack)
            // 必须在 createAnswer 前设定 codec 偏好，否则 SDP m-line 顺序已定。
            applyPreferredCodecs(handle.peerConnection, SessionRole.CONTROLLED)
            applyLowLatencySenderParams(
                handle.peerConnection,
                videoTrack,
                maxFramerate = governor.currentTargetFps,
            )
            videoSource.adaptOutputFormat(width, height, governor.currentTargetFps)
            capturer.startCapture(width, height, governor.currentTargetFps)

            displayManager.registerDisplayListener(displayListener, mainHandler)
            handle.displayListenerRegistered = true

            // 采集创建期间会话可能已被结束/替换：在 sessionLock 内一次性确认并提交状态，
            // 避免与 teardown 交错留下「已授权/Connecting」的幽灵状态。
            var aborted = false
            synchronized(sessionLock) {
                if (currentSession !== session || session.closing) {
                    aborted = true
                } else {
                    screenCapture.markCapturing()
                    updateScreenCapturePermission(active = true)
                    _state.value = WebRtcState.Negotiating
                }
            }
            if (aborted) {
                disposePeer(session)
                screenCapture.discardConsent()
                updateScreenCapturePermission(active = false)
                ScreenCaptureService.stop(appContext)
                return
            }
            drainBufferedSignals(session)
            armNegotiationWatchdog(session, handle)
            Log.i(
                TAG,
                "controlled media ready session=${session.sessionId} size=${width}x$height",
            )
        } catch (error: Throwable) {
            Log.e(TAG, "begin controlled capture failed", error)
            screenCapture.markError("无法启动屏幕采集")
            failSession(session, "无法启动屏幕采集")
        }
    }

    // ── 信令 ───────────────────────────────────────────────────

    private fun observeRepository() {
        scope.launch {
            repository.events.collect { event ->
                when (event) {
                    is RemoteEvent.Signal -> webRtcExecutor.execute { onSignal(event) }
                    is RemoteEvent.SessionEnded -> handleSessionEnded(event.sessionId)
                    is RemoteEvent.RealtimeReady -> onRealtimeReady()
                    // 旧版客户端会在进入会话页时直接上报占位 CONNECTED；此时还没有任何 SDP，
                    // 记录一条警告便于用 logcat 区分「旧包」与真正的 ICE 失败。
                    is RemoteEvent.SessionConnected ->
                        webRtcExecutor.execute { warnIfConnectedBeforeSdp(event.sessionId) }

                    // 服务端拒绝 OFFER/ANSWER/ICE 时不再让本端干等 watchdog：
                    // 会话未连通前收到这些错误立即失败并给出具体原因。
                    is RemoteEvent.SessionError -> webRtcExecutor.execute { onSessionError(event) }

                    else -> Unit
                }
            }
        }
        // 服务端确认 CONNECTED（WS 事件或 REST 对账）后立即停止上报重试循环；
        // 若会话刚从 REQUESTING 进入 CONNECTING（SESSION_STARTED 丢失后由对账补上），
        // 此时媒体可能早已连通，需要立即启动上报，而不是等下一次 PeerConnection 回调。
        scope.launch {
            repository.activeSession.collect { active ->
                val session = synchronized(sessionLock) { currentSession } ?: return@collect
                val handle = session.peer ?: return@collect
                val sameSession = active?.info?.sessionId == session.sessionId
                val confirmed = sameSession && active?.info?.status == SessionStatus.CONNECTED
                if (confirmed || !sameSession) {
                    handle.connectReportJob?.cancel()
                    handle.connectReportJob = null
                } else if (active?.info?.status == SessionStatus.CONNECTING) {
                    reportConnected(session, handle)
                }
            }
        }
    }

    /**
     * 控制端视频健康看门狗。
     *
     * 帧回调只记录“最近一帧时间”，这里统一把时间差映射为可观察状态：超过阈值没有新帧
     * 就进入 [RemoteVideoState.Stalled] 让 UI 锁定操作；恢复收帧后下一次帧回调会立刻回到
     * [RemoteVideoState.Streaming]。
     */
    private fun startRemoteVideoHealthWatchdog() {
        scope.launch {
            while (isActive) {
                delay(WebRtcConfig.REMOTE_VIDEO_HEALTH_CHECK_INTERVAL_MS)
                val session = synchronized(sessionLock) { currentSession }
                if (session?.role != SessionRole.CONTROLLER) {
                    if (_remoteVideoState.value != RemoteVideoState.Idle) {
                        _remoteVideoState.value = RemoteVideoState.Idle
                    }
                    continue
                }
                val next = remoteVideoHealth.evaluate(
                    nowMs = SystemClock.elapsedRealtime(),
                    hasActiveSession = true,
                    mediaConnected = _state.value is WebRtcState.Connected,
                )
                if (_remoteVideoState.value != next) {
                    _remoteVideoState.value = next
                }
            }
        }
    }

    private fun handleSessionEnded(sessionId: String) {
        signalBuffer.clear(sessionId)
        val session = synchronized(sessionLock) {
            currentSession?.takeIf { it.sessionId == sessionId }
        }
        if (session != null) teardown(session, WebRtcState.Idle, endSession = false)
    }

    /** 对端声称已连通、但本端还没收到任何远端 SDP：极大概率是旧包占位上报。 */
    private fun warnIfConnectedBeforeSdp(sessionId: String) {
        val session = synchronized(sessionLock) { currentSession } ?: return
        if (session.sessionId != sessionId) return
        val handle = session.peer ?: return
        if (handle.remoteNegotiationSeen) return
        Log.w(
            TAG,
            "SESSION_CONNECTED before remote SDP; peer may be an old build " +
                "session=$sessionId role=${session.role}",
        )
    }

    private fun onSessionError(event: RemoteEvent.SessionError) {
        val session = synchronized(sessionLock) { currentSession } ?: return
        if (event.sessionId != session.sessionId) return
        // 已连通后的 CONTROL/通话错误由 UI 提示，不在这里结束媒体。
        if (_state.value is WebRtcState.Connected) return
        val reason = when (event.code) {
            "DEVICE_OFFLINE" -> "对方实时连接已断开，请稍后重试"
            "SESSION_INVALID_STATE", "SESSION_NOT_FOUND" -> "会话状态已变化，请重新发起控制"
            "SESSION_NOT_ALLOWED" -> "会话校验失败，请重新发起控制"
            "RATE_LIMITED" -> event.retryAfter?.let { "操作过于频繁，请在 ${it} 秒后重试" }
                ?: "操作过于频繁，请稍后重试"

            else -> return
        }
        Log.w(
            TAG,
            "fail fast on server error code=${event.code} session=${session.sessionId} " +
                "role=${session.role}",
        )
        failSession(session, reason)
    }

    private fun onRealtimeReady() {
        val session = synchronized(sessionLock) { currentSession } ?: return
        // 重连期间可能漏掉 SESSION_ENDED：仓库在 AUTH_SUCCESS 后已按 sessionId 对账，
        // 这里若发现会话已不在活动列表，直接收敛媒体（不重复调用 endSession）。
        val active = repository.activeSession.value
        if (active == null || active.info.sessionId != session.sessionId) {
            teardown(session, WebRtcState.Idle, endSession = false)
            return
        }
        if (_state.value !is WebRtcState.Connected) return
        val handle = session.peer ?: return
        // 重连后强制重启一轮上报：旧循环可能已在退避等待中，重启可立即补一次。
        handle.connectReportJob?.cancel()
        handle.connectReportJob = null
        reportConnected(session, handle)
        // 重连后重新确认麦克风前台类型，覆盖后台切换被系统拒绝的情形。
        ensureCallAudioForegroundType()
        resyncAudioNegotiationIfNeeded(session)
    }

    /**
     * 服务端重连重放会补回断连窗口内的 offer/answer；若 3 秒后音频协商仍停在
     * Negotiating 且本端 offer 未收到应答（例如旧服务端没有重放能力），再重发一次。
     */
    private fun resyncAudioNegotiationIfNeeded(session: MediaSession) {
        val handle = session.peer ?: return
        if (session.role != SessionRole.CONTROLLER) return
        if (_callAudioState.value !is CallAudioState.Negotiating || !handle.audioOfferPending) return
        if (handle.audioResyncJob?.isActive == true) return
        handle.audioResyncJob = scope.launch {
            delay(AUDIO_RESYNC_DELAY_MS)
            if (!isCurrent(session) || session.peer !== handle) return@launch
            if (_callAudioState.value !is CallAudioState.Negotiating || !handle.audioOfferPending) return@launch
            Log.i(TAG, "resend audio offer after reconnect session=${session.sessionId}")
            createAudioOffer(session.sessionId)
        }
    }

    /** 事件已按提交顺序进入单线程 executor，因此这里的缓冲/处理不会和 start 并发。 */
    private fun onSignal(event: RemoteEvent.Signal) {
        val session = synchronized(sessionLock) { currentSession }
        if (session == null || session.sessionId != event.sessionId || session.closing) {
            signalBuffer.put(event.sessionId, event)
            return
        }
        val handle = session.peer
        if (handle == null) {
            signalBuffer.put(event.sessionId, event)
            return
        }
        when (event) {
            is RemoteEvent.WebRtcOffer -> {
                if (session.role != SessionRole.CONTROLLED) return
                if (!markSignalSeen(handle, event.requestId, "OFFER")) return
                Log.i(TAG, "recv offer session=${event.sessionId} chars=${event.sdp.length}")
                markRemoteNegotiationSeen(handle)
                enqueueRemoteDescription(session, handle, SessionDescription.Type.OFFER, event.sdp)
            }

            is RemoteEvent.WebRtcAnswer -> {
                if (session.role != SessionRole.CONTROLLER) return
                if (!markSignalSeen(handle, event.requestId, "ANSWER")) return
                Log.i(TAG, "recv answer session=${event.sessionId} chars=${event.sdp.length}")
                markRemoteNegotiationSeen(handle)
                enqueueRemoteDescription(session, handle, SessionDescription.Type.ANSWER, event.sdp)
            }

            is RemoteEvent.IceCandidateEvent -> {
                Log.d(
                    TAG,
                    "recv ice session=${event.sessionId} mid=${event.candidate.sdpMid} " +
                        "index=${event.candidate.sdpMLineIndex}",
                )
                handleRemoteIce(handle, event.candidate)
            }
        }
    }

    /** 重放的同一条 SDP 只处理一次；requestId 由服务端缓存原样带回。 */
    private fun markSignalSeen(handle: PeerHandle, requestId: String?, type: String): Boolean {
        if (requestId.isNullOrBlank()) return true
        if (!handle.seenSignalIds.add(requestId)) {
            Log.i(TAG, "duplicate $type ignored session=${handle.session.sessionId} requestId=$requestId")
            return false
        }
        return true
    }

    private fun drainBufferedSignals(session: MediaSession) {
        signalBuffer.take(session.sessionId).forEach { onSignal(it) }
    }

    /**
     * 媒体准备看门狗：从会话进入 Preparing 起算，直到 PeerConnection 创建完成。
     *
     * 被控端的采集授权/前台服务启动、控制端的 offer 创建都可能卡住，而此时还没有
     * PeerConnection 回调可依赖；没有这个定时器只能等对端 90/120 秒超时。
     */
    private fun armPrepareWatchdog(session: MediaSession) {
        session.prepareJob?.cancel()
        session.prepareJob = scope.launch {
            delay(WebRtcConfig.MEDIA_PREPARE_TIMEOUT_MS)
            webRtcExecutor.execute {
                if (!isCurrent(session) || session.peer != null) return@execute
                val reason = when (session.role) {
                    SessionRole.CONTROLLED -> "屏幕共享未能在预期时间内启动，请重新授权后再试"
                    SessionRole.CONTROLLER -> "画面连接未能在预期时间内启动，请重新发起控制"
                }
                Log.w(TAG, "prepare timeout session=${session.sessionId} role=${session.role}")
                failSession(session, reason)
            }
        }
    }

    private fun cancelPrepareWatchdog(session: MediaSession) {
        session.prepareJob?.cancel()
        session.prepareJob = null
    }

    /** SDP 已互换但 P2P 迟迟不连通：ICE 黑洞时不能只等服务端 120s。 */
    private fun armConnectWatchdog(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session) || session.peer !== handle) return
        if (handle.connectWatchdogJob?.isActive == true) return
        handle.connectWatchdogJob = scope.launch {
            delay(WebRtcConfig.MEDIA_CONNECT_TIMEOUT_MS)
            webRtcExecutor.execute {
                if (!isCurrent(session) || session.peer !== handle) return@execute
                if (_state.value is WebRtcState.Connected) return@execute
                Log.w(TAG, "connect timeout session=${session.sessionId} role=${session.role}")
                failSession(session, "画面通道未能建立，请检查两端网络后重新发起控制")
            }
        }
    }

    private fun cancelConnectWatchdog(handle: PeerHandle) {
        handle.connectWatchdogJob?.cancel()
        handle.connectWatchdogJob = null
    }

    /**
     * 启动 SDP 协商看门狗。
     *
     * 旧版客户端不会创建 PeerConnection，因此既不会发 offer 也不会回 answer；而此时它已经
     * 提前上报了占位的 SESSION_CONNECTED，服务端不会再用 120s 连接超时兜底。没有这个定时器，
     * 新客户端会永久停在“正在建立画面连接…”。
     */
    private fun armNegotiationWatchdog(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session) || session.peer !== handle) return
        if (handle.remoteNegotiationSeen || handle.negotiationJob != null) return
        val timeoutMs = when (session.role) {
            SessionRole.CONTROLLER -> WebRtcConfig.CONTROLLER_ANSWER_TIMEOUT_MS
            SessionRole.CONTROLLED -> WebRtcConfig.CONTROLLED_OFFER_TIMEOUT_MS
        }
        Log.i(
            TAG,
            "arm negotiation watchdog session=${session.sessionId} role=${session.role} " +
                "timeoutMs=$timeoutMs",
        )
        handle.negotiationJob = scope.launch {
            delay(timeoutMs)
            webRtcExecutor.execute {
                if (!isCurrent(session) || session.peer !== handle) return@execute
                if (handle.remoteNegotiationSeen || handle.remoteDescriptionReady) return@execute
                val reason = when (session.role) {
                    SessionRole.CONTROLLER ->
                        "等待被控端画面应答超时，请确认被控端已安装最新版本并完成屏幕授权"

                    SessionRole.CONTROLLED ->
                        "未收到控制端的画面请求，请确认控制端已安装最新版本"
                }
                Log.w(
                    TAG,
                    "negotiation timeout session=${session.sessionId} role=${session.role}",
                )
                failSession(session, reason)
            }
        }
    }

    private fun cancelNegotiationWatchdog(handle: PeerHandle) {
        handle.negotiationJob?.cancel()
        handle.negotiationJob = null
    }

    private fun markRemoteNegotiationSeen(handle: PeerHandle) {
        handle.remoteNegotiationSeen = true
        cancelNegotiationWatchdog(handle)
    }

    private fun enqueueRemoteDescription(
        session: MediaSession,
        handle: PeerHandle,
        type: SessionDescription.Type,
        sdp: String,
    ) {
        if (!isCurrent(session) || session.peer !== handle) return
        handle.pendingRemote = PendingRemote(type, sdp)
        if (handle.remoteApplyBusy || handle.answerBusy) return
        applyNextRemoteDescription(session, handle)
    }

    /**
     * 串行应用远端 SDP：一次只允许一个 setRemoteDescription；被控端在成功应用 offer 后
     * createAnswer，answer 发完才继续处理下一个 pending（支持 limited renegotiation）。
     */
    private fun applyNextRemoteDescription(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session) || session.peer !== handle) return
        val next = handle.pendingRemote
        if (next == null) {
            handle.remoteApplyBusy = false
            return
        }
        handle.pendingRemote = null
        handle.remoteApplyBusy = true
        // 音频重协商期间新 m-line 的 ICE 必须先暂存，等新 remoteDescription 应用后再 drain。
        handle.remoteDescriptionReady = false
        handle.peerConnection.setRemoteDescription(
            object : SdpObserverAdapter() {
                override fun onSetSuccess() {
                    webRtcExecutor.execute {
                        if (!isCurrent(session) || session.peer !== handle) return@execute
                        Log.i(TAG, "apply remote ${next.type} ok session=${session.sessionId}")
                        handle.remoteApplyBusy = false
                        handle.remoteDescriptionReady = true
                        markRemoteNegotiationSeen(handle)
                        armConnectWatchdog(session, handle)
                        drainRemoteIce(handle)
                        if (next.type == SessionDescription.Type.ANSWER) {
                            handle.audioOfferPending = false
                        }
                        // 同一会话的第二次通话不会再次触发 onTrack；SDP 交换完成即视为音频已建立。
                        if (handle.audioTransceiver != null &&
                            _callAudioState.value is CallAudioState.Negotiating
                        ) {
                            handle.remoteAudioTrack?.let { track ->
                                runCatching { track.setEnabled(true) }
                                    .onFailure { Log.w(TAG, "re-enable remote audio track failed: ${it.message}") }
                            }
                            _callAudioState.value = CallAudioState.Active(handle.localMuted, handle.remoteMuted)
                        }
                        if (next.type == SessionDescription.Type.OFFER) {
                            handle.answerBusy = true
                            createAnswer(session, handle)
                        } else {
                            applyNextRemoteDescription(session, handle)
                        }
                    }
                }

                override fun onSetFailure(error: String?) {
                    webRtcExecutor.execute {
                        Log.w(
                            TAG,
                            "setRemoteDescription ${next.type} failed session=${session.sessionId}: " +
                                error?.take(120),
                        )
                        failSession(session, "处理远端 SDP 失败")
                    }
                }
            },
            SessionDescription(next.type, next.sdp),
        )
    }

    private fun createOffer(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session) || session.peer !== handle) return
        handle.peerConnection.createOffer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) {
                        webRtcExecutor.execute { failSession(session, "创建 offer 失败") }
                        return
                    }
                    webRtcExecutor.execute {
                        if (!isCurrent(session) || session.peer !== handle) return@execute
                        handle.peerConnection.setLocalDescription(
                            object : SdpObserverAdapter() {
                                override fun onSetSuccess() {
                                    webRtcExecutor.execute {
                                        if (!isCurrent(session)) return@execute
                                        sendSdp(session, sdp.description, isOffer = true) {
                                            armNegotiationWatchdog(session, handle)
                                        }
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    webRtcExecutor.execute {
                                        failSession(session, "设置本地 offer 失败")
                                    }
                                }
                            },
                            sdp,
                        )
                    }
                }

                override fun onCreateFailure(error: String?) {
                    webRtcExecutor.execute { failSession(session, "创建 offer 失败") }
                }
            },
            MediaConstraints(),
        )
    }

    private fun createAnswer(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session) || session.peer !== handle) return
        handle.peerConnection.createAnswer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) {
                        webRtcExecutor.execute { failSession(session, "创建 answer 失败") }
                        return
                    }
                    webRtcExecutor.execute {
                        if (!isCurrent(session) || session.peer !== handle) return@execute
                        handle.peerConnection.setLocalDescription(
                            object : SdpObserverAdapter() {
                                override fun onSetSuccess() {
                                    webRtcExecutor.execute {
                                        if (!isCurrent(session)) return@execute
                                        sendSdp(session, sdp.description, isOffer = false) {
                                            handle.answerBusy = false
                                            applyNextRemoteDescription(session, handle)
                                        }
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    webRtcExecutor.execute {
                                        failSession(session, "设置本地 answer 失败")
                                    }
                                }
                            },
                            sdp,
                        )
                    }
                }

                override fun onCreateFailure(error: String?) {
                    webRtcExecutor.execute { failSession(session, "创建 answer 失败") }
                }
            },
            MediaConstraints(),
        )
    }

    private fun sendSdp(
        session: MediaSession,
        sdp: String,
        isOffer: Boolean,
        after: () -> Unit = {},
    ) {
        val requestId = nextRequestId(if (isOffer) "sig" else "ans")
        scope.launch {
            try {
                Log.i(
                    TAG,
                    "send ${if (isOffer) "offer" else "answer"} session=${session.sessionId} " +
                        "chars=${sdp.length}",
                )
                if (isOffer) {
                    repository.sendWebRtcOffer(session.sessionId, requestId, sdp)
                } else {
                    repository.sendWebRtcAnswer(session.sessionId, requestId, sdp)
                }
                webRtcExecutor.execute {
                    if (isCurrent(session)) after()
                }
            } catch (error: Exception) {
                Log.w(TAG, "send sdp failed: ${error.message}")
                failSession(session, "信令发送失败")
            }
        }
    }

    private fun handleRemoteIce(handle: PeerHandle, candidate: RemoteIceCandidate) {
        if (!handle.remoteDescriptionReady) {
            handle.iceBuffer.add(candidate)
            return
        }
        addNativeIce(handle, candidate)
    }

    private fun drainRemoteIce(handle: PeerHandle) {
        handle.iceBuffer.markRemoteDescriptionReady().forEach { addNativeIce(handle, it) }
    }

    private fun addNativeIce(handle: PeerHandle, candidate: RemoteIceCandidate) {
        if (candidate.candidate.isBlank()) return
        runCatching {
            handle.peerConnection.addIceCandidate(
                NativeIceCandidate(
                    candidate.sdpMid ?: "",
                    candidate.sdpMLineIndex ?: 0,
                    candidate.candidate,
                ),
            )
        }.onFailure { Log.w(TAG, "addIceCandidate failed: ${it.message}") }
    }

    // ── PeerConnection 回调 ───────────────────────────────────

    private fun createPeerObserver(session: MediaSession): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        postConnectionState(session, PeerConnection.PeerConnectionState.DISCONNECTED)

                    PeerConnection.IceConnectionState.FAILED ->
                        postConnectionState(session, PeerConnection.PeerConnectionState.FAILED)

                    else -> Unit
                }
            }

            override fun onStandardizedIceConnectionChange(
                newState: PeerConnection.IceConnectionState?,
            ) = Unit

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState != null) postConnectionState(session, newState)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit

            override fun onIceCandidate(candidate: NativeIceCandidate?) {
                val nativeCandidate = candidate ?: return
                val sdp = nativeCandidate.sdp?.takeIf { it.isNotBlank() } ?: return
                if (!isCurrent(session)) return
                Log.d(
                    TAG,
                    "send ice session=${session.sessionId} mid=${nativeCandidate.sdpMid} " +
                        "index=${nativeCandidate.sdpMLineIndex}",
                )
                val requestId = nextRequestId("ice")
                val remoteCandidate = RemoteIceCandidate(
                    candidate = sdp,
                    sdpMid = nativeCandidate.sdpMid,
                    sdpMLineIndex = nativeCandidate.sdpMLineIndex,
                )
                scope.launch {
                    runCatching {
                        repository.sendIceCandidate(session.sessionId, requestId, remoteCandidate)
                    }.onFailure { Log.w(TAG, "send ice candidate failed: ${it.message}") }
                }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out NativeIceCandidate>?) = Unit

            override fun onAddStream(stream: MediaStream?) = Unit

            override fun onRemoveStream(stream: MediaStream?) = Unit

            override fun onDataChannel(channel: DataChannel?) {
                if (channel == null) return
                webRtcExecutor.execute { attachPeerStatsChannel(session, channel) }
            }

            override fun onRenegotiationNeeded() = Unit

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track()
                if (track is AudioTrack) {
                    webRtcExecutor.execute { attachRemoteAudio(session, track) }
                    return
                }
                attachRemoteTrack(session, track)
            }

            override fun onRemoveTrack(receiver: RtpReceiver?) = Unit

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is AudioTrack) {
                    webRtcExecutor.execute { attachRemoteAudio(session, track) }
                    return
                }
                attachRemoteTrack(session, track)
            }
        }

    /**
     * 挂接双方互报网络指标的通道。
     *
     * 通道由控制端在 offer 前创建，被控端在这里从 onDataChannel 收到；
     * 同一个通道双向可用，两端各自发送本端快照。
     */
    private fun attachPeerStatsChannel(session: MediaSession, channel: DataChannel) {
        val handle = if (isCurrent(session)) session.peer else null
        if (handle == null) {
            runCatching { channel.dispose() }
            return
        }
        handle.dataChannel?.let { old -> runCatching { old.dispose() } }
        handle.dataChannel = channel
        channel.registerObserver(createPeerStatsObserver(session, handle, channel))
        _peerStats.value = null
    }

    private fun createPeerStatsObserver(
        session: MediaSession,
        handle: PeerHandle,
        channel: DataChannel,
    ): DataChannel.Observer = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            if (channel.state() == DataChannel.State.OPEN) {
                Log.i(TAG, "stats channel open session=${session.sessionId} role=${session.role}")
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            // ByteBuffer 只在回调期间有效，必须先拷贝再解析。
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val stats = PeerNetworkStatsCodec.decode(bytes.toString(Charsets.UTF_8)) ?: return
            webRtcExecutor.execute {
                if (!isCurrent(session) || session.peer !== handle) return@execute
                _peerStats.value = stats
                handle.peerStatsTimeoutJob?.cancel()
                handle.peerStatsTimeoutJob = scope.launch {
                    delay(WebRtcConfig.PEER_STATS_STALE_TIMEOUT_MS)
                    if (isCurrent(session) && session.peer === handle) {
                        _peerStats.value = null
                    }
                }
            }
        }
    }

    /** 把本端最新快照发给对端；通道未打开时静默跳过，下一轮采样会重试。 */
    private fun sendPeerStats(handle: PeerHandle, snapshot: WebRtcStatsProbe.StatsSnapshot) {
        val channel = handle.dataChannel ?: return
        if (channel.state() != DataChannel.State.OPEN) return
        val payload = PeerNetworkStatsCodec.encode(snapshot.toPeerNetworkStats())
        runCatching {
            channel.send(
                DataChannel.Buffer(ByteBuffer.wrap(payload.toByteArray(Charsets.UTF_8)), false)
            )
        }.onFailure { Log.w(TAG, "send peer stats failed: ${it.message}") }
    }

    private fun postConnectionState(
        session: MediaSession,
        newState: PeerConnection.PeerConnectionState,
    ) {
        webRtcExecutor.execute { handleConnectionState(session, newState) }
    }

    private fun handleConnectionState(
        session: MediaSession,
        newState: PeerConnection.PeerConnectionState,
    ) {
        if (!isCurrent(session)) return
        val handle = session.peer ?: return
        Log.i(
            TAG,
            "peer connection state=$newState session=${session.sessionId} role=${session.role}",
        )
        when (newState) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                cancelNegotiationWatchdog(handle)
                cancelConnectWatchdog(handle)
                handle.reconnectJob?.cancel()
                handle.reconnectJob = null
                _state.value = WebRtcState.Connected
                // 启动延迟观测：CONNECTED 起周期采样 getStats。
                if (handle.statsProbe == null) {
                    val probe = WebRtcStatsProbe(
                        scope = scope,
                        pcProvider = { handle.peerConnection },
                        roleName = { session.role.name },
                    )
                    handle.statsProbe = probe
                    handle.statsCollectJob = scope.launch {
                        probe.snapshot.collect { snapshot ->
                            _statsSnapshot.value = snapshot
                            sendPeerStats(handle, snapshot)
                            if (session.role == SessionRole.CONTROLLED) {
                                // 发送侧指标回到媒体线程再决策，保证与采集/编码参数串行。
                                webRtcExecutor.execute { applyQualitySample(handle, snapshot) }
                            }
                        }
                    }
                }
                handle.statsProbe?.start()
                if (session.role == SessionRole.CONTROLLER &&
                    _remoteVideoState.value == RemoteVideoState.Idle
                ) {
                    // 连通只是操作的前置条件之一；等待首帧期间仍然锁定 UI。
                    _remoteVideoState.value = RemoteVideoState.WaitingFirstFrame
                }
                if (session.role == SessionRole.CONTROLLED) {
                    runCatching {
                        handle.peerConnection.setBitrate(
                            WebRtcConfig.MIN_VIDEO_BITRATE_BPS,
                            WebRtcConfig.START_VIDEO_BITRATE_BPS,
                            WebRtcConfig.MAX_VIDEO_BITRATE_BPS,
                        )
                    }
                    // 协商完成后 encodings 才真正带上 SSRC/参数，这里再下发一次确保生效。
                    handle.localVideoTrack?.let { track ->
                        applyLowLatencySenderParams(
                            handle.peerConnection,
                            track,
                            maxFramerate = handle.qualityTargetFps,
                        )
                    }
                }
                reportConnected(session, handle)
            }

            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                handle.connectReportJob?.cancel()
                handle.connectReportJob = null
                if (handle.reconnectJob != null) return
                if (session.role == SessionRole.CONTROLLER) {
                    // 断开后旧画面随时可能冻结，立即收回操作权，等重连后的新帧再解锁。
                    remoteVideoHealth.reset()
                    _remoteVideoState.value = RemoteVideoState.WaitingFirstFrame
                }
                handle.statsProbe?.stop()
                // 断线后对端指标随时会过期，立即收回到「检测中」。
                _peerStats.value = null
                handle.peerStatsTimeoutJob?.cancel()
                handle.peerStatsTimeoutJob = null
                handle.lastFrameAtMs = 0L
                _state.value = WebRtcState.Reconnecting
                handle.reconnectJob = scope.launch {
                    delay(WebRtcConfig.RECONNECT_GRACE_MS)
                    webRtcExecutor.execute {
                        if (isCurrent(session) &&
                            session.peer === handle &&
                            _state.value is WebRtcState.Reconnecting
                        ) {
                            failSession(session, "视频连接中断")
                        }
                    }
                }
            }

            PeerConnection.PeerConnectionState.FAILED,
            PeerConnection.PeerConnectionState.CLOSED -> {
                handle.statsProbe?.stop()
                failSession(session, "视频连接失败")
            }

            else -> Unit
        }
    }

    /** 远端音轨默认处于 disabled；收到后必须显式启用，WebRTC 音频引擎才会经系统输出播放。 */
    private fun attachRemoteAudio(session: MediaSession, track: AudioTrack) {
        if (!isCurrent(session)) return
        val handle = session.peer ?: return
        // 不按 id 过早返回：同一会话的第二次通话要重新启用上次挂断时禁用的远端轨。
        runCatching { track.setEnabled(true) }
            .onFailure { Log.w(TAG, "enable remote audio failed: ${it.message}") }
        handle.remoteAudioTrack = track
        handle.audioOfferPending = false
        _callAudioState.value = CallAudioState.Active(handle.localMuted, handle.remoteMuted)
        Log.i(TAG, "remote audio attached session=${session.sessionId}")
    }

    private fun attachRemoteTrack(session: MediaSession, track: MediaStreamTrack?) {
        if (track !is VideoTrack) return
        webRtcExecutor.execute {
            if (!isCurrent(session)) return@execute
            val handle = session.peer ?: return@execute
            if (handle.remoteVideoTrack?.id() == track.id()) return@execute

            // 换轨后旧轨道的“最近收帧时间”不再可信，先回到等待首帧。
            if (session.role == SessionRole.CONTROLLER) {
                remoteVideoHealth.reset()
                _remoteVideoState.value = RemoteVideoState.WaitingFirstFrame
            }
            handle.remoteVideoTrack?.let { old ->
                handle.resolutionSink?.let { sink -> runCatching { old.removeSink(sink) } }
                renderer?.let { currentRenderer -> runCatching { old.removeSink(currentRenderer) } }
            }
            val resolutionSink = object : VideoSink {
                override fun onFrame(frame: VideoFrame?) {
                    // 帧的所有权归 WebRTC 的 Java sink 包装器（onFrame 返回后自动 release），
                    // 这里只读取尺寸，不能额外调用 frame.release()。
                    if (frame == null) return
                    // 会话结束后仍可能有少量在途帧，不能借它们把状态改回“可操作”。
                    if (!isCurrent(session)) return
                    val frameAtMs = SystemClock.elapsedRealtime()
                    remoteVideoHealth.onFrame(frameAtMs)
                    // 帧到达间隔 P50/P95：区分「帧没到（网络/编码）」与「渲染线程卡住」。
                    val lastAt = handle.lastFrameAtMs
                    if (lastAt > 0L) handle.statsProbe?.recordFrameInterval(frameAtMs - lastAt)
                    handle.lastFrameAtMs = frameAtMs
                    if (session.role == SessionRole.CONTROLLER &&
                        _state.value is WebRtcState.Connected &&
                        _remoteVideoState.value != RemoteVideoState.Streaming
                    ) {
                        _remoteVideoState.value = RemoteVideoState.Streaming
                    }
                    val width = frame.rotatedWidth
                    val height = frame.rotatedHeight
                    val previous = _remoteVideoSize.value
                    if (previous == null ||
                        previous.width != width ||
                        previous.height != height
                    ) {
                        _remoteVideoSize.value = RemoteVideoSize(width, height)
                    }
                }
            }
            handle.resolutionSink = resolutionSink
            handle.remoteVideoTrack = track
            track.addSink(resolutionSink)
            renderer?.let { currentRenderer ->
                runCatching { track.addSink(currentRenderer) }
            }
        }
    }

    /**
     * 在 PeerConnection 连通后上报 SESSION_CONNECTED，并持续重试直到服务端确认。
     *
     * 只发一次会在 WS 抖动/服务端广播丢失时让控制端永久停在「连接中…」；这里用
     * [ConnectReportBackoff] 的确定性预算重报，服务端 `connect()` 幂等并会向请求方补发
     * CONNECTED，因此重报既能兜底丢帧，也能自愈「服务端已 CONNECTED 但本端没收到」。
     */
    private fun reportConnected(session: MediaSession, handle: PeerHandle) {
        if (!isCurrent(session)) return
        synchronized(handle) {
            if (handle.connectReportJob?.isActive == true) return
            handle.connectReportJob = scope.launch {
                var attempt = 0
                while (isActive) {
                    val waitMs = ConnectReportBackoff.delayFor(attempt) ?: break
                    if (waitMs > 0) delay(waitMs)
                    if (!shouldReportConnected(session, handle)) break
                    Log.i(TAG, "report SESSION_CONNECTED attempt=$attempt session=${session.sessionId} role=${session.role}")
                    if (attempt == 0) {
                        // 立即对账：若服务端早已 CONNECTED（只是本端漏帧），不必等下一个轮询周期。
                        runCatching { repository.refreshActiveSession() }
                    }
                    runCatching { repository.sendSessionConnected(session.sessionId) }
                        .onFailure { Log.w(TAG, "send SESSION_CONNECTED failed: ${it.message}") }
                    attempt++
                }
            }
        }
    }

    /** 只有「媒体仍连通且服务端会话尚未确认」时才值得重报，避免对已结束/已确认的会话空转。 */
    private fun shouldReportConnected(session: MediaSession, handle: PeerHandle): Boolean {
        if (!isCurrent(session) || session.peer !== handle) return false
        if (_state.value !is WebRtcState.Connected) return false
        val active = repository.activeSession.value ?: return false
        return active.info.sessionId == session.sessionId &&
            active.info.status == SessionStatus.CONNECTING
    }

    // ── 编码约束与 codec 偏好 ─────────────────────────────────

    /**
     * 通过 transceiver 的 codec 偏好，把 H.264 High Profile 排到协商列表最前。
     *
     * 背景：从项目初始到现在都没有调用 setCodecPreferences，SDP m-line 顺序由 libwebrtc
     * 默认决定（通常 VP8 优先）。Android ARM 上 VP8 多为 libvpx 软编，同码率下文字清晰度
     * 低于硬件 H.264 High Profile（CABAC + 8x8 变换对文字边缘尤其有利），且单帧 CPU 更高。
     * 排序策略：H264 HP → H264 其他档（Main/Baseline 兜底）→ VP8/VP9（保证任意一端不支持
     * H264 时仍能协商成功，绝不黑屏）。
     *
     * 必须在 createOffer / createAnswer 之前调用：偏好写入 transceiver 后会影响后续生成的
     * SDP m-line 顺序。任一步失败只 warn，不阻断建连——回退到默认协商不会比现状更差。
     */
    private fun applyPreferredCodecs(pc: PeerConnection, role: SessionRole) {
        if (!WebRtcConfig.LOW_LATENCY_PROFILE || !WebRtcConfig.PREFER_H264_HIGH_PROFILE) return
        runCatching {
            val factory = peerConnectionFactory ?: return@runCatching
            // 被控端只发不收（sender capabilities），控制端只收不发（receiver capabilities）。
            val caps = if (role == SessionRole.CONTROLLED) {
                factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            } else {
                factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            }
            val h264 = caps.codecs.filter { it.name.equals("H264", ignoreCase = true) }
            if (h264.isEmpty()) return@runCatching
            // profile-level-id 前两位 "64" = High Profile，"4d" = Main Profile。
            val high = h264.filter {
                it.parameters?.get("profile-level-id")?.startsWith("64", ignoreCase = true) == true
            }
            val preferred = high +
                h264.filter { it !in high } +
                caps.codecs.filter { !it.name.equals("H264", true) }
            pc.transceivers
                .filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                .forEach { trx ->
                    val err = trx.setCodecPreferences(preferred)
                    Log.i(
                        TAG,
                        "codec prefs role=${role.name} isError=${err.isError()} " +
                            "high=${high.size} h264=${h264.size} " +
                            "order=${preferred.map { it.name }.distinct()}",
                    )
                }
        }.onFailure { error ->
            Log.w(TAG, "apply codec preferences failed: ${error.message}")
        }
    }

    /**
     * 给视频发送端下发低延迟编码约束。
     *
     * - `MAINTAIN_FRAMERATE`：带宽不足时优先降分辨率而不是降帧率，远程操作的“跟手”感依赖帧率。
     * - `maxFramerate` 与采集帧率对齐，避免编码器按更高帧率排队。
     * - `maxBitrate` 与码率上限一致，限制突发导致的发送侧排队。
     *
     * 参数下发失败不阻断建连：拿不到 sender 或 native 拒绝时只是回到默认行为。
     */
    private fun applyLowLatencySenderParams(
        pc: PeerConnection,
        track: VideoTrack,
        maxFramerate: Int = WebRtcConfig.SENDER_MAX_FRAMERATE,
        maxBitrateBps: Int = WebRtcConfig.SENDER_MAX_BITRATE_BPS,
    ) {
        if (!WebRtcConfig.LOW_LATENCY_PROFILE) return
        runCatching {
            val sender: RtpSender = pc.senders.firstOrNull { it.track()?.id() == track.id() }
                ?: return@runCatching
            val params = sender.parameters ?: return@runCatching
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            params.encodings.firstOrNull()?.let { encoding ->
                encoding.maxFramerate = maxFramerate
                encoding.maxBitrateBps = maxBitrateBps
            }
            val applied = sender.setParameters(params)
            Log.i(
                TAG,
                "low-latency sender params applied=$applied maxBitrate=$maxBitrateBps " +
                    "maxFps=$maxFramerate",
            )
        }.onFailure { error ->
            Log.w(TAG, "apply low-latency sender params failed: ${error.message}")
        }
    }

    /**
     * 把一次发送侧采样交给自适应阶梯，档位变化时同步调整采集与编码参数。
     *
     * 只在 [webRtcExecutor] 上调用：adaptOutputFormat 与 RtpSender 参数必须和采集生命周期串行。
     * 首次采样没有 framesEncoded 差分（outFps 为空）时直接跳过。
     *
     * 拿到编码器类型后先做软/硬编分流：软编（模拟器、无硬编设备）固定 30fps + 1600 长边并
     * 停用阶梯。软编跑不动 60fps，阶梯只会在 cpu 受限时一路降分辨率且永远无法回升。
     */
    private fun applyQualitySample(handle: PeerHandle, snapshot: WebRtcStatsProbe.StatsSnapshot) {
        if (!isCurrent(handle.session) || handle.session.peer !== handle) return
        if (handle.videoSource == null) return

        if (handle.softwareEncoding == null) {
            val hardware = snapshot.codecHardware
            // stats 里 codec 的 hardware 字段偶发缺失，此时用模拟器特征兜底判定，
            // 避免软编设备因为拿不到字段而继续走 60fps 阶梯。
            val software = hardware == false || (hardware == null && isEmulator)
            if (software || hardware == true) {
                handle.softwareEncoding = software
                if (software) {
                    handle.qualityGovernor = null
                    applyCaptureProfile(
                        handle = handle,
                        longSide = WebRtcConfig.SOFTWARE_ENCODE_LONG_SIDE,
                        targetFps = WebRtcConfig.SOFTWARE_ENCODE_FPS,
                        reason = "software-encoder",
                        snapshot = snapshot,
                    )
                }
            }
        }
        if (handle.softwareEncoding == true) return

        val governor = handle.qualityGovernor ?: return
        val outFps = snapshot.outFps ?: return
        val decision = governor.onSample(
            nowMs = SystemClock.elapsedRealtime(),
            outFps = outFps,
            qualityLimitationReason = snapshot.qualityLimitationReason,
            sendQueueMs = snapshot.sendQueueMs,
        )
        if (decision.longSide == handle.qualityLongSide &&
            decision.targetFps == handle.qualityTargetFps
        ) {
            return
        }
        applyCaptureProfile(
            handle = handle,
            longSide = decision.longSide,
            targetFps = decision.targetFps,
            reason = "adaptive",
            snapshot = snapshot,
        )
    }

    /**
     * 应用一档采集参数：同时改采集尺寸与输出格式，帧率变化时重下发 RtpSender 参数。
     *
     * 必须同时调用 changeCaptureFormat：只改 adaptOutputFormat 时，提高长边仅放大已有的
     * 采集画面，不会恢复真实清晰度。
     */
    private fun applyCaptureProfile(
        handle: PeerHandle,
        longSide: Int,
        targetFps: Int,
        reason: String,
        snapshot: WebRtcStatsProbe.StatsSnapshot? = null,
    ) {
        val previousLongSide = handle.qualityLongSide
        val previousFps = handle.qualityTargetFps
        handle.qualityLongSide = longSide
        handle.qualityTargetFps = targetFps
        val (width, height) = captureSize(longSide)
        handle.captureWidth = width
        handle.captureHeight = height
        runCatching {
            handle.capturer?.changeCaptureFormat(width, height, targetFps)
        }
        runCatching {
            handle.videoSource?.adaptOutputFormat(width, height, targetFps)
        }
        if (previousFps != targetFps) {
            handle.localVideoTrack?.let { track ->
                applyLowLatencySenderParams(
                    handle.peerConnection,
                    track,
                    maxFramerate = targetFps,
                )
            }
        }
        Log.i(
            TAG,
            "capture profile reason=$reason longSide=$previousLongSide->$longSide " +
                "fps=$previousFps->$targetFps size=${width}x$height" +
                (snapshot?.let {
                    " outFps=${it.outFps} limit=${it.qualityLimitationReason} sendQ=${it.sendQueueMs}"
                } ?: ""),
        )
    }

    // ── 采集尺寸 ──────────────────────────────────────────────

    private fun captureSize(
        longSide: Int = WebRtcConfig.DEFAULT_CAPTURE_LONG_SIDE,
    ): Pair<Int, Int> {
        val bounds = runCatching {
            val windowManager =
                appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.maximumWindowMetrics.bounds
        }.getOrNull()

        var width = bounds?.width() ?: 0
        var height = bounds?.height() ?: 0
        if (width <= 0 || height <= 0) {
            val metrics = appContext.resources.displayMetrics
            width = metrics.widthPixels
            height = metrics.heightPixels
        }
        val sourceLongSide = maxOf(width, height).coerceAtLeast(1)
        val scale = if (sourceLongSide > longSide) {
            longSide.toFloat() / sourceLongSide
        } else {
            1f
        }
        return evenDimension((width * scale).roundToInt()) to
            evenDimension((height * scale).roundToInt())
    }

    private fun evenDimension(value: Int): Int =
        ((value.coerceAtLeast(2)) / 2 * 2).coerceAtLeast(2)

    private fun updateControlledCaptureSize() {
        val session = synchronized(sessionLock) { currentSession } ?: return
        if (session.role != SessionRole.CONTROLLED) return
        val handle = session.peer ?: return
        val (width, height) = captureSize(handle.qualityLongSide)
        if (width == handle.captureWidth && height == handle.captureHeight) return
        handle.captureWidth = width
        handle.captureHeight = height
        runCatching {
            handle.capturer?.changeCaptureFormat(width, height, handle.qualityTargetFps)
        }
        runCatching {
            handle.videoSource?.adaptOutputFormat(width, height, handle.qualityTargetFps)
        }
    }

    private fun createMediaProjectionCallback(session: MediaSession): MediaProjection.Callback =
        object : MediaProjection.Callback() {
            override fun onStop() {
                // 系统停止投影只影响视频；语音复用同一条 PeerConnection，不能一并 teardown。
                webRtcExecutor.execute { onVideoCaptureStopped(session) }
            }
        }

    /** 投影被系统停止：释放视频采集资源，保留 PeerConnection 与音频轨，等待重新授权。 */
    private fun onVideoCaptureStopped(session: MediaSession) {
        if (!isCurrent(session)) return
        val handle = session.peer ?: return
        Log.w(TAG, "screen capture stopped, voice session kept session=${session.sessionId}")
        runCatching { handle.capturer?.stopCapture() }
        runCatching { handle.capturer?.dispose() }
        handle.capturer = null
        runCatching { handle.surfaceTextureHelper?.dispose() }
        handle.surfaceTextureHelper = null
        runCatching { handle.videoSource?.dispose() }
        handle.videoSource = null
        runCatching { handle.localVideoTrack?.dispose() }
        handle.localVideoTrack = null
        screenCapture.markError("屏幕共享已暂停，语音仍在继续，请重新授权投屏")
        updateScreenCapturePermission(active = false)
    }

    // ── 生命周期 ───────────────────────────────────────────────

    private fun hasActiveSession(sessionId: String): Boolean {
        val active = repository.activeSession.value ?: return false
        return active.info.sessionId == sessionId && active.info.status.isActive
    }

    private fun isCurrent(session: MediaSession): Boolean =
        synchronized(sessionLock) { currentSession === session && !session.closing }

    /**
     * 统一收敛入口：清空当前会话、停止采集/服务、更新权限与状态，异步释放 WebRTC 资源。
     * 失败时由 [failSession] 额外通知服务端结束会话。
     */
    private fun teardown(
        session: MediaSession,
        nextState: WebRtcState,
        endSession: Boolean,
    ) {
        synchronized(sessionLock) {
            if (session.closing) return
            session.closing = true
            if (currentSession === session) currentSession = null
        }
        Log.i(
            TAG,
            "teardown session=${session.sessionId} role=${session.role} " +
                "nextState=$nextState endSession=$endSession",
        )
        if (session.role == SessionRole.CONTROLLED) {
            screenCapture.markStopped()
            updateScreenCapturePermission(active = false)
        }
        cancelPrepareWatchdog(session)
        _remoteVideoSize.value = null
        remoteVideoHealth.reset()
        _remoteVideoState.value = RemoteVideoState.Idle
        // 快照是全 App 单例：会话结束必须清零，否则新会话页会残留上一会话的指标。
        _statsSnapshot.value = WebRtcStatsProbe.StatsSnapshot()
        _peerStats.value = null
        _state.value = nextState
        signalBuffer.clear(session.sessionId)
        webRtcExecutor.execute {
            // 先释放 MediaProjection/采集，再停前台服务；避免 FGS 先消失导致投影被系统提前终止。
            disposePeer(session)
            val current = synchronized(sessionLock) { currentSession }
            when (session.role) {
                SessionRole.CONTROLLED -> {
                    // 若已有新的受控会话在复用该服务，不要误停新会话的采集。
                    if (current == null || current.role != SessionRole.CONTROLLED) {
                        ScreenCaptureService.stop(appContext)
                    }
                }
                SessionRole.CONTROLLER -> {
                    // 若已有新的控制会话在复用该服务，不要误停新会话的保活。
                    if (current == null || current.role != SessionRole.CONTROLLER) {
                        ControlSessionService.stop(appContext)
                    }
                }
            }
        }
        if (endSession) {
            scope.launch {
                runCatching { repository.endSession(session.sessionId) }
                    .onFailure { Log.w(TAG, "end session failed: ${it.message}") }
            }
        }
    }

    private fun failSession(session: MediaSession, reason: String) {
        if (!isCurrent(session)) return
        Log.w(TAG, "media session failed session=${session.sessionId} reason=$reason")
        teardown(session, WebRtcState.Failed(reason), endSession = true)
    }

    private fun disposePeer(session: MediaSession) {
        val handle = session.peer ?: return
        session.peer = null
        cancelNegotiationWatchdog(handle)
        cancelConnectWatchdog(handle)
        handle.reconnectJob?.cancel()
        handle.reconnectJob = null
        handle.connectReportJob?.cancel()
        handle.connectReportJob = null
        handle.audioResyncJob?.cancel()
        handle.audioResyncJob = null
        handle.statsProbe?.stop()
        handle.statsProbe = null
        handle.statsCollectJob?.cancel()
        handle.statsCollectJob = null
        handle.peerStatsTimeoutJob?.cancel()
        handle.peerStatsTimeoutJob = null
        runCatching { handle.dataChannel?.dispose() }
        handle.dataChannel = null

        val remoteTrack = handle.remoteVideoTrack
        if (remoteTrack != null) {
            handle.resolutionSink?.let { sink -> runCatching { remoteTrack.removeSink(sink) } }
            renderer?.let { currentRenderer ->
                runCatching { remoteTrack.removeSink(currentRenderer) }
            }
        }
        handle.resolutionSink = null
        handle.remoteVideoTrack = null

        if (handle.displayListenerRegistered) {
            runCatching { displayManager.unregisterDisplayListener(displayListener) }
            handle.displayListenerRegistered = false
        }
        runCatching { handle.capturer?.stopCapture() }
        runCatching { handle.capturer?.dispose() }
        runCatching { handle.surfaceTextureHelper?.dispose() }
        runCatching { handle.videoSource?.dispose() }
        runCatching { handle.localVideoTrack?.dispose() }
        handle.remoteAudioTrack = null
        runCatching { handle.localAudioTrack?.dispose() }
        runCatching { handle.audioSource?.dispose() }
        handle.localAudioTrack = null
        handle.audioSource = null
        handle.audioTransceiver = null
        _callAudioState.value = CallAudioState.Idle
        runCatching { handle.peerConnection.close() }
        runCatching { handle.peerConnection.dispose() }
    }

    private fun updateScreenCapturePermission(active: Boolean) {
        val permissions = repository.localPermissions.value
        repository.updateLocalPermissions(
            screenCapture = active,
            accessibility = permissions.accessibility,
        )
    }

    private fun nextRequestId(prefix: String): String =
        "${prefix}_${System.currentTimeMillis()}_${requestSequence.incrementAndGet()}"

    private class MediaSession(
        val sessionId: String,
        val role: SessionRole,
    ) {
        @Volatile
        var peer: PeerHandle? = null

        @Volatile
        var closing: Boolean = false

        /** Preparing 阶段看门狗；PeerConnection 创建后取消。 */
        var prepareJob: Job? = null
    }

    /** 一条会话对应的 WebRTC 资源；除标记 volatile 的字段外只在 [webRtcExecutor] 上访问。 */
    private inner class PeerHandle(val session: MediaSession) {
        lateinit var peerConnection: PeerConnection
        @Volatile
        var remoteVideoTrack: VideoTrack? = null
        var localVideoTrack: VideoTrack? = null
        var videoSource: VideoSource? = null
        var capturer: VideoCapturer? = null
        var surfaceTextureHelper: SurfaceTextureHelper? = null
        var resolutionSink: VideoSink? = null
        var audioSource: AudioSource? = null
        var localAudioTrack: AudioTrack? = null
        var remoteAudioTrack: AudioTrack? = null
        var audioTransceiver: RtpTransceiver? = null
        var audioOfferPending = false
        var localMuted = false
        var remoteMuted = false
        var displayListenerRegistered = false
        var captureWidth = 0
        var captureHeight = 0

        /** 发送侧自适应画质阶梯；仅被控端会话创建，所有字段只在 [webRtcExecutor] 上读写。 */
        var qualityGovernor: CaptureQualityGovernor? = null
        var qualityLongSide = WebRtcConfig.DEFAULT_CAPTURE_LONG_SIDE
        var qualityTargetFps = WebRtcConfig.CAPTURE_FPS

        /** null=尚未拿到编码器信息；true=软件编码，固定参数且不再参与自适应阶梯。 */
        var softwareEncoding: Boolean? = null

        val iceBuffer = IceCandidateBuffer()
        var remoteDescriptionReady = false
        var pendingRemote: PendingRemote? = null
        var remoteApplyBusy = false
        var answerBusy = false
        var reconnectJob: Job? = null
        var negotiationJob: Job? = null
        /** SDP 已互换但 P2P 未连通时的兜底看门狗。 */
        var connectWatchdogJob: Job? = null
        var audioResyncJob: Job? = null
        /** SESSION_CONNECTED 上报循环；媒体连通且服务端尚未确认时存活。 */
        @Volatile
        var connectReportJob: Job? = null
        var remoteNegotiationSeen = false
        /** 服务端重放的 SDP 可能重复；按 requestId 去重，避免重复协商。 */
        val seenSignalIds = mutableSetOf<String>()

        /** 延迟诊断探针；只在 PeerConnection 生命周期内存在。 */
        var statsProbe: WebRtcStatsProbe? = null
        var statsCollectJob: Job? = null

        /** 双方互报网络指标的通道；控制端创建，被控端从 onDataChannel 接收。 */
        @Volatile
        var dataChannel: DataChannel? = null
        var peerStatsTimeoutJob: Job? = null

        /** 上一帧到达的 elapsedRealtime，用于计算帧间隔 P50/P95；解码线程写、观测线程读。 */
        @Volatile
        var lastFrameAtMs = 0L
    }

    private data class PendingRemote(
        val type: SessionDescription.Type,
        val sdp: String,
    )

    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "ClanWebRtc"
        /** 接听时等待前台服务确认麦克风类型的最长时间。 */
        const val FGS_SWITCH_TIMEOUT_MS = 1_000L
        /** 重连后等待服务端重放的宽限时间，之后才考虑重发 offer。 */
        const val AUDIO_RESYNC_DELAY_MS = 3_000L
    }
}
