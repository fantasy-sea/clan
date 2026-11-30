package com.fantaysea.clan.ui.screens.session

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fantaysea.clan.core.di.LocalCallManager
import com.fantaysea.clan.core.di.LocalClanRepository
import com.fantaysea.clan.core.di.LocalNavigator
import com.fantaysea.clan.core.di.LocalSessionTerminationCoordinator
import com.fantaysea.clan.core.di.LocalWebRtcManager
import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.ControlCommand
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.model.SessionRole
import com.fantaysea.clan.data.model.SessionStatus
import com.fantaysea.clan.data.repository.RemoteEvent
import com.fantaysea.clan.media.CallAudioState
import com.fantaysea.clan.media.PeerNetworkStats
import com.fantaysea.clan.media.RemoteVideoSize
import com.fantaysea.clan.media.RemoteVideoState
import com.fantaysea.clan.media.WebRtcStartResult
import com.fantaysea.clan.media.WebRtcState
import com.fantaysea.clan.media.WebRtcStatsProbe
import com.fantaysea.clan.ui.components.CallControlButtons
import com.fantaysea.clan.ui.components.CallPulseDot
import com.fantaysea.clan.ui.components.CallRequestDialog
import com.fantaysea.clan.ui.components.RemoteVideoSurface
import com.fantaysea.clan.ui.components.callStatusColor
import com.fantaysea.clan.ui.components.callStatusText
import com.fantaysea.clan.ui.components.formatCallTime
import com.fantaysea.clan.ui.components.rememberMicrophonePermission
import com.fantaysea.clan.ui.components.fitVideoRect
import com.fantaysea.clan.ui.icons.ClanIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * 控制端页面（有状态入口）。
 *
 * 进入 CONNECTING 后由 [LocalWebRtcManager] 创建 PeerConnection 并发送 offer；
 * `SESSION_CONNECTED` 只在 PeerConnection 真正连通后由 manager 上报。
 * 页面负责渲染远端画面、按画面区域归一化触摸坐标，并通过 CONTROL 发送
 * 点击/滑动/返回/Home/最近任务，展示 PERMISSION_STATUS 与命令结果。
 *
 * 该函数只承担副作用与数据绑定：读取 CompositionLocal、启动/停止媒体、收集仓库事件。
 * 纯界面部分在 [ControlSessionScreenContent]，可在不依赖真实媒体与仓库的情况下预览。
 *
 * 远端画面按 [com.fantaysea.clan.ui.components.fitVideoRect] 等比居中；触摸事件绑定在同一矩形上，避免黑边造成坐标偏移。
 *
 * 操作前提是“视频流正常”：服务端 CONNECTED + 本地 PeerConnection Connected + 已收到首帧
 * + 最近仍持续收帧。任一条件不满足时页面锁定全部操作，`sendCommand` 也会在发送前
 * 再次校验，避免状态竞态期间误发 CONTROL。
 */
@Composable
fun SessionControlScreen(peer: Device) {
    val navigator = LocalNavigator.current
    val repository = LocalClanRepository.current
    val webRtc = LocalWebRtcManager.current
    val callManager = LocalCallManager.current
    val termination = LocalSessionTerminationCoordinator.current
    val active by repository.activeSession.collectAsState()
    val session = active?.takeIf { it.role == SessionRole.CONTROLLER && it.peer.id == peer.id }
    val sessionId = session?.info?.sessionId
    val connected = session?.info?.status == SessionStatus.CONNECTED
    val mediaState by webRtc.state.collectAsState()
    val remoteVideoSize by webRtc.remoteVideoSize.collectAsState()
    val remoteVideoState by webRtc.remoteVideoState.collectAsState()
    val call by callManager.callState.collectAsState()
    val callAudio by callManager.audioState.collectAsState()
    val stats by webRtc.statsSnapshot.collectAsState()
    val peerStats by webRtc.peerStats.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showEndConfirm by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    var callSeconds by remember { mutableIntStateOf(0) }
    var permissionStatus by remember(sessionId) { mutableStateOf<RemoteEvent.PermissionStatus?>(null) }
    var lastNotifiedFailure by remember(sessionId) { mutableStateOf<String?>(null) }

    BackHandler(enabled = session != null) { showEndConfirm = true }
    // 媒体失败时保留会话页展示具体原因，避免自动返回后 Toast/Snackbar 一闪而过。
    RememberSessionEnd(repository, sessionId) {
        if (webRtc.state.value !is WebRtcState.Failed) navigator.back()
    }

    // 进入 CONNECTING 后创建 PeerConnection 并发 offer；重复调用由 manager 幂等处理，
    // Activity 重建/旋转时只会重新绑定渲染器，不会重建媒体链路。
    LaunchedEffect(sessionId, session?.info?.status) {
        val sid = sessionId ?: return@LaunchedEffect
        val currentSession = session ?: return@LaunchedEffect
        if (currentSession.info.status != SessionStatus.CONNECTING &&
            currentSession.info.status != SessionStatus.CONNECTED
        ) {
            return@LaunchedEffect
        }
        if (webRtc.startController(sid) == WebRtcStartResult.UNAVAILABLE) {
            snackbarHostState.showSnackbar("当前无法启动视频连接")
        }
    }

    // 媒体失败时 manager 会结束服务端会话；这里只负责把原因展示出来。
    LaunchedEffect(mediaState) {
        val failed = mediaState as? WebRtcState.Failed ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(failed.reason)
    }

    LaunchedEffect(sessionId) {
        val sid = sessionId ?: return@LaunchedEffect
        repository.events.collect { event ->
            when (event) {
                is RemoteEvent.PermissionStatus -> if (event.sessionId == sid) {
                    permissionStatus = event
                }

                is RemoteEvent.ControlCommandResult -> if (event.sessionId == sid) {
                    if (event.result == RemoteEvent.ControlResultStatus.FAILED) {
                        // 连续失败（例如被控端无障碍被关闭）只提示一次相同原因，避免刷屏。
                        val reason = event.reason ?: "被控端未执行"
                        if (lastNotifiedFailure != reason) {
                            lastNotifiedFailure = reason
                            scope.launch { snackbarHostState.showSnackbar("操作失败：$reason") }
                        }
                    } else {
                        lastNotifiedFailure = null
                    }
                }

                is RemoteEvent.SessionError -> if (event.sessionId == sid) {
                    scope.launch { snackbarHostState.showSnackbar(event.message) }
                }

                else -> Unit
            }
        }
    }

    LaunchedEffect(Unit) {
        callManager.messages.collect { message -> snackbarHostState.showSnackbar(message) }
    }

    val requestMicForStart = rememberMicrophonePermission(
        onGranted = {
            val sid = sessionId
            if (sid != null && callManager.callState.value == null) {
                scope.launch {
                    runCatching { callManager.startCall(sid, peer) }
                        .onFailure { snackbarHostState.showSnackbar(it.message ?: "发起通话失败") }
                }
            }
        },
        onDenied = { scope.launch { snackbarHostState.showSnackbar("需要麦克风权限才能通话") } },
    )
    val requestMicForAccept = rememberMicrophonePermission(
        onGranted = { scope.launch { callManager.respond(accept = true) } },
        onDenied = {
            scope.launch {
                callManager.respond(accept = false, reason = "MIC_PERMISSION_DENIED")
                snackbarHostState.showSnackbar("需要麦克风权限才能接听")
            }
        },
    )

    if (session == null) {
        SessionUnavailable(
            onBack = { navigator.back() },
            reason = (mediaState as? WebRtcState.Failed)?.reason,
        )
        return
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000.milliseconds)
            seconds++
        }
    }

    // 通话计时：仅在真正连通（Active）后开始累加，协商期间不跑秒，挂断后归零。
    val callActive = call?.isActive == true
    LaunchedEffect(callActive) {
        if (!callActive) {
            callSeconds = 0
            return@LaunchedEffect
        }
        while (true) {
            delay(1000.milliseconds)
            callSeconds++
        }
    }

    val sendCommand: (ControlCommand) -> Unit = sendCommand@{ command ->
        // 发送前按实时值复核所有前置条件：拖动过程中画面可能刚好停滞/重连，
        // 只看重组时捕获的布尔值不够。
        val activeSession = repository.activeSession.value
        val currentCall = callManager.callState.value
        if (currentCall != null && currentCall.isRinging) {
            scope.launch { snackbarHostState.showSnackbar("通话等待接听中，已暂停远程操作") }
            return@sendCommand
        }
        val canSend = activeSession != null &&
                activeSession.info.sessionId == sessionId &&
                activeSession.role == SessionRole.CONTROLLER &&
                activeSession.info.status == SessionStatus.CONNECTED &&
                webRtc.state.value is WebRtcState.Connected &&
                webRtc.remoteVideoState.value == RemoteVideoState.Streaming &&
                webRtc.remoteVideoSize.value != null
        if (!canSend) {
            scope.launch { snackbarHostState.showSnackbar("画面未就绪，暂不能操作") }
        } else {
            val sid = sessionId
            scope.launch {
                runCatching { repository.sendControl(sid, command) }
                    .onFailure {
                        snackbarHostState.showSnackbar(
                            it.message ?: "发送控制指令失败"
                        )
                    }
            }
        }
    }

    ControlSessionScreenContent(
        state = ControlSessionUiState(
            peer = peer,
            connected = connected,
            mediaState = mediaState,
            remoteVideoState = remoteVideoState,
            remoteVideoSize = remoteVideoSize,
            permissionStatus = permissionStatus,
            seconds = seconds,
            callSeconds = callSeconds,
            endConfirmVisible = showEndConfirm,
            call = call,
            callAudio = callAudio,
            stats = stats,
            peerStats = peerStats,
        ),
        snackbarHostState = snackbarHostState,
        video = { modifier -> RemoteVideoSurface(manager = webRtc, modifier = modifier) },
        onRequestEnd = { showEndConfirm = true },
        onConfirmEnd = {
            showEndConfirm = false
            scope.launch {
                sessionId?.let { sid -> termination.end(sid, "controller_user") }
                navigator.back()
            }
        },
        onDismissEnd = { showEndConfirm = false },
        onTap = { x, y -> sendCommand(ControlCommand.Tap(x, y)) },
        onSwipe = { x1, y1, x2, y2 -> sendCommand(ControlCommand.Swipe(x1, y1, x2, y2)) },
        onBackCommand = { sendCommand(ControlCommand.Back) },
        onHomeCommand = { sendCommand(ControlCommand.Home) },
        onRecentsCommand = { sendCommand(ControlCommand.Recents) },
        onStartCall = requestMicForStart,
        onAcceptCall = requestMicForAccept,
        onRejectCall = { scope.launch { callManager.respond(accept = false) } },
        onCancelCall = { scope.launch { callManager.hangUp() } },
        onToggleMute = { scope.launch { callManager.toggleMute() } },
        onHangUp = { scope.launch { callManager.hangUp() } },
    )
}

/**
 * 控制端顶部状态条的语义阶段。
 *
 * 单独抽成枚举而不是直接拼接文案：阶段判定与文案映射分离后可在无 Compose 环境下单测，
 * 也避免「媒体已连通但会话未确认」被误折叠成「连接中…」。
 */
internal enum class ControlStatusPhase {
    CALL_ACTIVE,
    CALL_DIALING,
    CALL_RINGING,
    MEDIA_FAILED,
    MEDIA_RECONNECTING,
    READY,
    VIDEO_STALLED,
    AWAITING_SESSION_CONFIRM,
    SESSION_READY_NO_VIDEO,
    CONNECTING,
}

/**
 * 控制端界面渲染所需的全部状态。
 *
 * 只包含可展示/可交互的数据，不包含媒体管理器或仓库引用，便于构造任意状态做预览。
 */
@Immutable
internal data class ControlSessionUiState(
    val peer: Device,
    val connected: Boolean = false,
    val mediaState: WebRtcState = WebRtcState.Idle,
    val remoteVideoState: RemoteVideoState = RemoteVideoState.Idle,
    val remoteVideoSize: RemoteVideoSize? = null,
    val permissionStatus: RemoteEvent.PermissionStatus? = null,
    val seconds: Int = 0,
    val callSeconds: Int = 0,
    val endConfirmVisible: Boolean = false,
    val call: ActiveCall? = null,
    val callAudio: CallAudioState = CallAudioState.Idle,
    val stats: WebRtcStatsProbe.StatsSnapshot = WebRtcStatsProbe.StatsSnapshot(),
    val peerStats: PeerNetworkStats? = null,
) {
    /** PeerConnection 已连通（首帧可能尚未到达）。 */
    val mediaConnected: Boolean
        get() = mediaState is WebRtcState.Connected

    /** WebRTC 已连通、已收到首帧，并且最近仍在持续收帧。 */
    val videoReady: Boolean
        get() = mediaConnected &&
                remoteVideoState == RemoteVideoState.Streaming &&
                remoteVideoSize != null

    /**
     * 控制端是否允许操作被控端。
     *
     * 服务端只在会话 CONNECTED 后转发 CONTROL，且在语音呼叫等待中（Requesting/Ringing）
     * 暂停操作，防止控制端直接操作被控端的接听弹窗；接通（Active/Negotiating）或通话结束后自动恢复。
     */
    val canControl: Boolean
        get() = connected && videoReady && (call == null || call.inCall)

    /** 顶部状态条阶段；判定顺序与操作门控保持一致。 */
    val statusPhase: ControlStatusPhase
        get() = when {
            call?.inCall == true -> ControlStatusPhase.CALL_ACTIVE
            call?.isRinging == true && call.isInitiator -> ControlStatusPhase.CALL_DIALING
            call?.isRinging == true -> ControlStatusPhase.CALL_RINGING
            mediaState is WebRtcState.Failed -> ControlStatusPhase.MEDIA_FAILED
            mediaState is WebRtcState.Reconnecting -> ControlStatusPhase.MEDIA_RECONNECTING
            canControl -> ControlStatusPhase.READY
            connected && remoteVideoState == RemoteVideoState.Stalled -> ControlStatusPhase.VIDEO_STALLED
            mediaConnected && !connected -> ControlStatusPhase.AWAITING_SESSION_CONFIRM
            connected -> ControlStatusPhase.SESSION_READY_NO_VIDEO
            else -> ControlStatusPhase.CONNECTING
        }
}

/**
 * 控制端界面（纯 UI，无副作用）。
 *
 * 不读取 CompositionLocal、不注册 BackHandler、不启动/停止媒体，也不订阅仓库事件：
 * 状态全部由 [state] 传入，交互全部通过回调上抛，远端画面通过 [video] 插槽注入。
 * 因此可以直接在 `@Preview` 中渲染（见 `ControlSessionPreview.kt`）。
 *
 * 生产代码传入真实的 [RemoteVideoSurface]；预览传入静态占位画面。
 */
@Composable
internal fun ControlSessionScreenContent(
    state: ControlSessionUiState,
    snackbarHostState: SnackbarHostState,
    video: @Composable (Modifier) -> Unit,
    onRequestEnd: () -> Unit,
    onConfirmEnd: () -> Unit,
    onDismissEnd: () -> Unit,
    onTap: (Double, Double) -> Unit,
    onSwipe: (Double, Double, Double, Double) -> Unit,
    onBackCommand: () -> Unit,
    onHomeCommand: () -> Unit,
    onRecentsCommand: () -> Unit,
    onStartCall: () -> Unit = {},
    onAcceptCall: () -> Unit = {},
    onRejectCall: () -> Unit = {},
    onCancelCall: () -> Unit = {},
    onToggleMute: () -> Unit = {},
    onHangUp: () -> Unit = {},
) {
    val peer = state.peer
    val canControl = state.canControl

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF141414))
    ) {


        // ── 顶部状态条（通话态紧凑条）──
        // 通话控件整合进顶部 chrome 区，镜像区不再叠加任何通话浮层。
        // 这样控制端既能看到被控端完整的画面（含其底部通话条），自己的挂断也不会与被控端重叠。
        val topCall = state.call
        val topCallAccent =
            if (topCall != null) callStatusColor(topCall, state.callAudio) else Color(0xFF81D4FA)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding(),
            color = Color(0xCC141414),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(canControl)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = peer.deviceName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                        )
                        val statusText = when (state.statusPhase) {
                            ControlStatusPhase.CALL_ACTIVE -> "语音通话中 · 可远程操作"
                            ControlStatusPhase.CALL_DIALING -> "正在呼叫… · 远程操作已暂停"
                            ControlStatusPhase.CALL_RINGING -> "来电中 · 远程操作已暂停"
                            ControlStatusPhase.MEDIA_FAILED -> "媒体连接失败"
                            ControlStatusPhase.MEDIA_RECONNECTING -> "画面重连中…"
                            ControlStatusPhase.READY -> "画面正常 · 可远程操作"
                            ControlStatusPhase.VIDEO_STALLED -> "画面中断 · 操作暂停"
                            ControlStatusPhase.AWAITING_SESSION_CONFIRM ->
                                if (state.videoReady) "画面已连通 · 正在同步会话状态…"
                                else "画面已连通 · 等待会话确认…"

                            ControlStatusPhase.SESSION_READY_NO_VIDEO -> "已连接 · 等待画面"
                            ControlStatusPhase.CONNECTING -> "连接中…"
                        }
                        val statusAccent = when (state.statusPhase) {
                            ControlStatusPhase.READY -> Color(0xFF81C784)
                            ControlStatusPhase.AWAITING_SESSION_CONFIRM -> Color(0xFF4FC3F7)
                            else -> Color(0xFFFFB74D)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusAccent,
                        )
                    }
                    Text(
                        text = formatDuration(state.seconds),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFBDBDBD),
                    )
                    // 未通话时保持单行布局：通话 + 结束按钮
                    if (topCall == null || !topCall.inCall) {
                        if (state.connected && state.mediaState is WebRtcState.Connected && topCall == null) {
                            Spacer(modifier = Modifier.width(12.dp))
                            TextButton(onClick = onStartCall) {
                                Text("通话", color = Color(0xFF81D4FA))
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        TextButton(onClick = onRequestEnd) {
                            Text("结束", color = Color(0xFFFF6B6B))
                        }
                    }
                }
                // 网络指标：仅在媒体连通后展示，重连/失败期间隐藏，避免展示过期数值。
                if (state.mediaConnected) {
                    Spacer(modifier = Modifier.height(8.dp))
                    ConnectionStatsRow(
                        self = state.stats,
                        peer = state.peerStats,
                        showFps = true,
                        onDarkChrome = true,
                        // 10dp 状态圆点 + 10dp 间距，与设备名列左对齐。
                        modifier = Modifier.padding(start = 20.dp),
                    )
                }
                // 通话控制行：静音 / 挂断 / 结束停靠在顶部，不再悬浮于镜像之上
                if (topCall != null && topCall.inCall) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CallPulseDot(color = topCallAccent)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = callStatusText(topCall, state.callAudio),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = topCallAccent,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = formatCallTime(state.callSeconds),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFF9E9E9E),
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        CallControlButtons(
                            call = topCall,
                            onToggleMute = onToggleMute,
                            onHangUp = onHangUp,
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        TextButton(onClick = onRequestEnd) {
                            Text("结束", color = Color(0xFFFF6B6B))
                        }
                    }
                }
            }
        }
        // ── 远端画面：只占顶部状态条与底部控制条之间的剩余高度 ──
        // weight(1f) 让容器拿到两条栏测量后的剩余空间（fillMaxSize 会吃掉全部高度，
        // 把底栏挤成 0 高）；fillMaxWidth 保证等比缩放后画面水平居中。
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            val density = LocalDensity.current
            val containerWidth = with(density) { maxWidth.toPx() }
            val containerHeight = with(density) { maxHeight.toPx() }
            val videoSize = state.remoteVideoSize
            val videoRect = videoSize?.let {
                fitVideoRect(it.width, it.height, containerWidth, containerHeight)
            }
            val videoModifier = if (videoRect != null) {
                Modifier
                    .align(Alignment.Center)
                    .size(
                        width = with(density) { videoRect.width.toDp() },
                        height = with(density) { videoRect.height.toDp() },
                    )
            } else {
                Modifier.fillMaxSize()
            }

            Box(
                modifier = videoModifier,
                contentAlignment = Alignment.Center,
            ) {
                video(Modifier.fillMaxSize(1F))
                // 触摸层独立于 AndroidView，保证 SurfaceView 不会吞掉 Compose 手势；
                // 坐标以视频显示区域为 [0,1]，黑边区域不产生控制指令。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(canControl, videoSize) {
                            // 视频未就绪/停滞/重连时不识别任何手势；发送侧还会再复核一次。
                            if (!canControl || videoSize == null) {
                                return@pointerInput
                            }
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val start = down.position
                                var end = start
                                var dragged = false
                                var pressed = true
                                while (pressed) {
                                    val event = awaitPointerEvent()
                                    val change =
                                        event.changes.firstOrNull { it.id == down.id } ?: break
                                    end = change.position
                                    if ((end - start).getDistance() > viewConfiguration.touchSlop) dragged =
                                        true
                                    change.consume()
                                    pressed = event.changes.any { it.pressed }
                                }
                                val width = size.width.toFloat().coerceAtLeast(1f)
                                val height = size.height.toFloat().coerceAtLeast(1f)
                                val startX = (start.x / width).coerceIn(0f, 1f).toDouble()
                                val startY = (start.y / height).coerceIn(0f, 1f).toDouble()
                                val endX = (end.x / width).coerceIn(0f, 1f).toDouble()
                                val endY = (end.y / height).coerceIn(0f, 1f).toDouble()
                                if (dragged) {
                                    onSwipe(startX, startY, endX, endY)
                                } else {
                                    onTap(startX, startY)
                                }
                            }
                        },
                )
                if (videoSize == null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = ClanIcons.TouchApp,
                            contentDescription = null,
                            tint = Color(0xFF6E6E6E),
                            modifier = Modifier.size(72.dp),
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "正在查看「${peer.deviceName}」的屏幕",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFFBDBDBD),
                        )
                        Text(
                            text = when (state.mediaState) {
                                WebRtcState.Idle,
                                WebRtcState.Preparing -> "正在准备画面…"

                                WebRtcState.Negotiating -> "正在建立画面连接…"
                                WebRtcState.Reconnecting -> "画面重连中…"
                                WebRtcState.Connected -> "正在等待第一帧…"
                                is WebRtcState.Failed -> "媒体连接失败"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF757575),
                        )
                    }
                }
            }
            // Snackbar 叠在画面区域内、控制条上方，不参与 Column 布局，
            // 避免显示/消失时挤压画面（原来的 150dp 占位会顶起底栏）。
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            )
            // 镜像区保持纯净：不再叠加控制端的通话浮层。
            // 被控端自己的通话条会随画面一起镜像到此处（停靠在其画面底部），
            // 两端控件分区明确，不会出现两个挂断按钮重叠。
        }

        // ── 底部控制条：带上导航栏 inset，避免压到系统导航栏下面 ──
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xE6141414))
                .navigationBarsPadding()
                .padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {


            if (state.permissionStatus?.accessibility == false) {
                Text(
                    text = "被控端未开启无障碍控制，操作可能无效",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFF8A65),
                )
                Spacer(modifier = Modifier.height(2.dp))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                ControlPadButton(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    "返回",
                    enabled = canControl,
                ) {
                    onBackCommand()
                }
                ControlPadButton(Icons.Filled.Home, "主页", enabled = canControl) {
                    onHomeCommand()
                }
                ControlPadButton(ClanIcons.Apps, "最近任务", enabled = canControl) {
                    onRecentsCommand()
                }
            }

        }
    }

    val ringingCall = state.call
    if (ringingCall != null && ringingCall.isRinging) {
        CallRequestDialog(
            call = ringingCall,
            onAcceptWithPermission = onAcceptCall,
            onReject = onRejectCall,
            onCancel = onCancelCall,
        )
    }

    if (state.endConfirmVisible) {
        AlertDialog(
            onDismissRequest = onDismissEnd,
            title = { Text("结束控制") },
            text = { Text("确定结束对「${peer.deviceName}」的远程控制吗？") },
            confirmButton = {
                TextButton(onClick = onConfirmEnd) { Text("结束") }
            },
            dismissButton = {
                TextButton(onClick = onDismissEnd) { Text("继续控制") }
            },
        )
    }
}

@Composable
internal fun SessionUnavailable(onBack: () -> Unit, reason: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "会话已结束",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            reason ?: "远程控制会话已结束或尚未建立，请重新发起控制。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(onClick = onBack) { Text("返回") }
    }
}

/**
 * 画面未就绪时叠在视频顶部的锁定提示。
 *
 * 不注册 pointerInput，因此不会拦截下层触摸层的事件；锁定本身由触摸层 early-return 实现。
 */
@Composable
private fun LockBanner(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = Color(0xCC000000),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                tint = Color(0xFFFFB74D),
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = Color(0xFFE0E0E0),
            )
        }
    }
}


@Composable
private fun StatusDot(connected: Boolean) {
    val transition = rememberInfiniteTransition(label = "conn")
    val alpha by transition.animateFloat(
        0.4f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "connAlpha",
    )
    Box(
        modifier = Modifier
            .size(10.dp)
            .alpha(if (connected) 1f else alpha)
            .clip(CircleShape)
            .background(if (connected) Color(0xFF81C784) else Color(0xFFFFB74D)),
    )
}

@Composable
private fun ControlPadButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Icon(
        icon,
        contentDescription = label,
        tint = if (enabled) Color.White else Color(0xFF5F5F5F),
        modifier = Modifier
            .size(26.dp)
            .clickable(enabled = enabled, onClick = onClick)
    )
}
