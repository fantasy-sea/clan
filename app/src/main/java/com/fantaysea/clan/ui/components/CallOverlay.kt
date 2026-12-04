package com.fantaysea.clan.ui.components

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.CallPhase
import com.fantaysea.clan.media.CallAudioState
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 申请麦克风权限并回调；已授权时直接执行 [onGranted]。
 * 发起和接听都走这里，避免权限状态与 CallManager 状态失配。
 */
@Composable
fun rememberMicrophonePermission(
    onGranted: () -> Unit,
    onDenied: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val grantedCallback by rememberUpdatedState(onGranted)
    val deniedCallback by rememberUpdatedState(onDenied)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) grantedCallback() else deniedCallback()
    }
    return remember(launcher) {
        {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                grantedCallback()
            } else {
                launcher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
}

/** 来电/去电弹窗。接听按钮内部负责申请麦克风权限。启用 SecureOn 防止录屏流截获弹窗及按钮。 */
@Composable
fun CallRequestDialog(
    call: ActiveCall,
    onAcceptWithPermission: () -> Unit,
    onReject: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!call.isInitiator) onReject() },
        properties = DialogProperties(
            // SecureOn 会触发 FLAG_SECURE，导致 MediaProjection 虚拟显示暂停，
            // 进而使 WebRTC 视频流中断并最终终止远程控制会话。改为 Inherit，
            // 继承宿主 Activity 的安全标志即可。
            securePolicy = SecureFlagPolicy.Inherit,
        ),
        title = { Text(if (call.isInitiator) "正在呼叫…" else "语音通话邀请") },
        text = {
            Text(
                if (call.isInitiator) {
                    "正在呼叫「${call.peer.deviceName}」，请等待对方接听。"
                } else {
                    "「${call.peer.deviceName}」邀请你进行语音通话。"
                },
            )
        },
        confirmButton = {
            if (call.isInitiator) {
                TextButton(onClick = onCancel) { Text("取消") }
            } else {
                Button(onClick = onAcceptWithPermission) { Text("接听") }
            }
        },
        dismissButton = {
            if (!call.isInitiator) {
                TextButton(onClick = onReject) { Text("拒绝") }
            }
        },
    )
}

/**
 * 通话状态文案 —— 两端共用。
 *
 * 控制端能看到被控端画面，因此镜像内被控端显示的状态必须与控制端一致，
 * 否则会出现「一边已静音、另一边语音通话中」的语义分裂。
 */
internal fun callStatusText(call: ActiveCall, audioState: CallAudioState): String = when {
    call.phase == CallPhase.Negotiating ||
        audioState is CallAudioState.Negotiating -> "正在建立语音…"

    call.remoteMuted -> "对方已静音"
    call.localMuted -> "已静音"
    else -> "语音通话中"
}

/** 状态强调色：建立中灰蓝 / 静音橙 / 通话中浅蓝。 */
internal fun callStatusColor(call: ActiveCall, audioState: CallAudioState): Color = when {
    call.phase == CallPhase.Negotiating ||
        audioState is CallAudioState.Negotiating -> Color(0xFF90A4AE)

    call.remoteMuted || call.localMuted -> Color(0xFFFFB74D)
    else -> Color(0xFF81D4FA)
}

/** 通话状态脉冲点（语义色 + 呼吸动画）。 */
@Composable
internal fun CallPulseDot(color: Color, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "callPulse")
    val alpha by transition.animateFloat(
        0.45f,
        1f,
        infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "callPulseAlpha",
    )
    Box(
        modifier = modifier
            .size(9.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(color),
    )
}

/**
 * 通话控制按钮组：静音 / 取消静音 + 挂断。
 *
 * 两端共用这一组按钮，保证交互与配色一致；差异只在停靠位置：
 * 控制端整合进顶部状态条，被控端停靠在内容列底部。
 *
 * [compact] 用于被控端停靠条（更小字号/内边距），避免镜像里显得笨重。
 */
@Composable
internal fun CallControlButtons(
    call: ActiveCall,
    onToggleMute: () -> Unit,
    onHangUp: () -> Unit,
    compact: Boolean = false,
) {
    val labelStyle = if (compact) MaterialTheme.typography.labelMedium
    else MaterialTheme.typography.labelLarge
    val padH = if (compact) 10.dp else 12.dp
    val padV = if (compact) 4.dp else 6.dp
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (call.localMuted) "取消静音" else "静音",
            style = labelStyle,
            fontWeight = FontWeight.Medium,
            color = if (call.localMuted) Color(0xFFFFCC80) else Color(0xFF81D4FA),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF1A3A44))
                .clickable(onClick = onToggleMute)
                .padding(horizontal = padH, vertical = padV),
        )
        Text(
            text = "挂断",
            style = labelStyle,
            fontWeight = FontWeight.Medium,
            color = Color(0xFFFF8A80),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF4A1E1E))
                .clickable(onClick = onHangUp)
                .padding(horizontal = padH, vertical = padV),
        )
    }
}

/**
 * 被控端底部停靠通话条：状态 + 计时 + 静音/挂断。
 *
 * 停靠在内容列底部（停止共享上方），不悬浮、不占用顶部红色「被控中」横幅，
 * 因此控制端镜像里看到的是这条停靠在底部的通话条，与控制端顶部控件分区明确。
 */
@Composable
internal fun DockedCallStrip(
    call: ActiveCall,
    audioState: CallAudioState,
    elapsedSeconds: Int,
    onToggleMute: () -> Unit,
    onHangUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = callStatusColor(call, audioState)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF2A2A2A),
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CallPulseDot(color = accent)
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = callStatusText(call, audioState),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
                Text(
                    text = formatCallTime(elapsedSeconds),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF9E9E9E),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            CallControlButtons(
                call = call,
                onToggleMute = onToggleMute,
                onHangUp = onHangUp,
                compact = true,
            )
        }
    }
}

/** 通话时长格式化 mm:ss（与会话时长共用同一格式）。 */
internal fun formatCallTime(totalSeconds: Int): String {
    val m = totalSeconds / 60
    val s = totalSeconds % 60
    return "${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
}

/**
 * 立即展示最新提示：先取消排队协程并关闭当前展示中的 Snackbar，
 * 防止通话终态提示（如「对方拒绝通话」）被前置操作失败提示阻塞 4 秒。
 */
internal class LatestSnackbarController(
    private val hostState: SnackbarHostState,
    private val scope: CoroutineScope,
) {
    private var currentJob: Job? = null

    fun show(message: String) {
        currentJob?.cancel()
        hostState.currentSnackbarData?.dismiss()
        currentJob = scope.launch { hostState.showSnackbar(message) }
    }
}
