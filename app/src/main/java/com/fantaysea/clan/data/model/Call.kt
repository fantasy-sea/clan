package com.fantaysea.clan.data.model

import androidx.compose.runtime.Immutable

/** 语音通话生命周期；与 WebRtcState（视频链路）独立。 */
enum class CallPhase {
    Idle,
    Requesting,
    Ringing,
    Negotiating,
    Active,
    Ending,
}

/** 当前进行中的通话。会话结束后不再保留。 */
@Immutable
data class ActiveCall(
    val callId: String,
    val sessionId: String,
    val peer: Device,
    val isInitiator: Boolean,
    val phase: CallPhase = CallPhase.Ringing,
    val localMuted: Boolean = false,
    val remoteMuted: Boolean = false,
    val expiresAt: Long? = null,
    /** 结束/拒绝原因码，用于 UI 给出明确提示。 */
    val reason: String? = null,
    /** 主叫发起时的本地临时 requestId；用于 CALL_RINGING 换号后仍能关联服务端 ERROR。 */
    val clientRequestId: String? = null,
) {
    val isRinging: Boolean
        get() = phase == CallPhase.Requesting || phase == CallPhase.Ringing

    val inCall: Boolean
        get() = phase == CallPhase.Negotiating || phase == CallPhase.Active

    val isActive: Boolean
        get() = phase == CallPhase.Active
}
