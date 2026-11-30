package com.fantaysea.clan.media

import com.fantaysea.clan.data.model.ActiveCall
import com.fantaysea.clan.data.model.CallPhase
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.repository.RemoteEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归测试：服务端 ERROR 帧必须收敛通话状态，杜绝「正在呼叫」弹窗卡死。
 *
 * 直接测试顶层纯函数 [resolveCallError]，无需构造 CallManager（避免依赖 WebRtc/Android）。
 */
class CallManagerErrorTest {

    private val peer = Device(
        id = "dev_peer",
        deviceName = "妈妈的手机",
        platform = "ANDROID",
        model = "Pixel 8",
        androidVersion = "16",
        lastOnlineAt = null,
        createdAt = null,
    )

    private fun call(
        callId: String = "call_temp_1",
        sessionId: String = "session_1",
        phase: CallPhase = CallPhase.Requesting,
        clientRequestId: String? = "call_temp_1",
    ) = ActiveCall(
        callId = callId,
        sessionId = sessionId,
        peer = peer,
        isInitiator = true,
        phase = phase,
        clientRequestId = clientRequestId,
    )

    private fun error(
        code: String,
        requestId: String? = "call_temp_1",
        sessionId: String? = "session_1",
    ) = RemoteEvent.SessionError(
        requestId = requestId,
        sessionId = sessionId,
        code = code,
        message = "server error",
    )

    @Test
    fun `unsupported message concludes call with root-cause hint`() {
        val result = resolveCallError(error("UNSUPPORTED_MESSAGE"), call())

        assertTrue(result.shouldConclude)
        assertTrue(result.message.contains("不支持"))
        assertTrue(result.message.contains("升级"))
        assertFalse(result.unknownCode)
    }

    @Test
    fun `unknown error code still concludes call with fallback message`() {
        // 这是原 `else -> null ?: return` 静默丢弃 bug 的核心回归点。
        val result = resolveCallError(error("SOMETHING_NEW"), call())

        assertTrue(result.shouldConclude)
        assertTrue(result.message.isNotBlank())
        assertTrue(result.unknownCode)
    }

    @Test
    fun `known business codes keep their original messages`() {
        assertEquals("对方正在通话中，请稍后再试", resolveCallError(error("CALL_BUSY"), call()).message)
        assertEquals("通话请求已被拒绝", resolveCallError(error("CALL_NOT_ALLOWED"), call()).message)
        assertEquals("通话已结束", resolveCallError(error("CALL_NOT_IN_PROGRESS"), call()).message)
        assertEquals("对方未接听", resolveCallError(error("CALL_TIMEOUT"), call()).message)
        assertEquals("对方不在线，通话已结束", resolveCallError(error("DEVICE_OFFLINE"), call()).message)
        assertEquals("操作过于频繁，请稍后再试", resolveCallError(error("RATE_LIMITED"), call()).message)
    }

    @Test
    fun `default internal error code is handled by fallback`() {
        // WsEventMapper 在 ERROR 帧缺 code 时默认填 INTERNAL_ERROR，也必须收敛。
        val result = resolveCallError(error("INTERNAL_ERROR"), call())

        assertTrue(result.shouldConclude)
        assertTrue(result.message.isNotBlank())
    }

    @Test
    fun `mismatched request id does not conclude call`() {
        val result = resolveCallError(error("UNSUPPORTED_MESSAGE", requestId = "other_request"), call())

        assertFalse(result.shouldConclude)
        assertEquals("", result.message)
    }

    @Test
    fun `mismatched session id does not conclude call`() {
        val result = resolveCallError(error("UNSUPPORTED_MESSAGE", sessionId = "other_session"), call())

        assertFalse(result.shouldConclude)
        assertEquals("", result.message)
    }

    @Test
    fun `works across all active call phases`() {
        // 无论处于 Requesting / Ringing / Negotiating / Active，关联 ERROR 都应收敛。
        CallPhase.entries.forEach { phase ->
            val result = resolveCallError(error("UNSUPPORTED_MESSAGE"), call(phase = phase))
            assertTrue("phase=$phase 未收敛", result.shouldConclude)
        }
    }

    @Test
    fun `terminal event still matches when repository already cleared the call`() {
        // 回归点：仓库先清 activeCall 再广播终态，CallManager 必须靠 trackedCall 兜底，
        // 否则不会释放唤醒锁/麦克风资源，也不会提示"对方拒绝通话"。
        val tracked = call(callId = "call_ulid_1")
        assertTrue(isTerminalCallEventFor("call_ulid_1", "session_1", null, tracked))
    }

    @Test
    fun `initiator temporary call id falls back to session identity`() {
        val requesting = call(callId = "call_12345", phase = CallPhase.Requesting)
        assertTrue(isTerminalCallEventFor("call_ulid_1", "session_1", requesting, requesting))
        assertFalse(isTerminalCallEventFor("call_ulid_1", "session_other", requesting, requesting))
    }

    @Test
    fun `callee does not use session fallback and stale calls are ignored`() {
        val callee = call(callId = "call_ulid_1", clientRequestId = null)
            .copy(isInitiator = false, phase = CallPhase.Ringing)
        assertFalse(isTerminalCallEventFor("call_ulid_2", "session_1", null, callee))
        assertFalse(isTerminalCallEventFor("call_ulid_1", "session_1", null, null))
    }

    @Test
    fun `initiator tracked call matches server callId even when repository already cleared activeCall`() {
        // 回归点：仓库先清 activeCall 后发事件，而 trackedCall 仍持有临时 callId 时，
        // CallManager 仍须匹配并释放本地计时器/唤醒锁、弹出"对方拒绝通话"。
        val tracked = call(callId = "call_temp_1", phase = CallPhase.Requesting)
        assertTrue(isTerminalCallEventFor("call_ulid_2", "session_1", null, tracked))
        assertFalse(isTerminalCallEventFor("call_ulid_2", "session_other", null, tracked))
    }

    @Test
    fun `error carrying original client requestId concludes call after callId swap`() {
        val swapped = call(callId = "call_ulid_1", clientRequestId = "call_temp_1")
        val result = resolveCallError(error("CALL_BUSY", requestId = "call_temp_1"), swapped)

        assertTrue(result.shouldConclude)
        assertEquals("对方正在通话中，请稍后再试", result.message)
    }

    @Test
    fun `establishing error with server assigned id still concludes pending outgoing call`() {
        // 回归点：CALL_RINGING 尚未到达时本地 callId 仍是临时值，服务端已用 ULID 回 ERROR，
        // 必须按 sessionId + 主叫 + Requesting 兜底，否则「正在呼叫…」弹窗会永久滞留。
        val requesting = call(callId = "call_temp_1", phase = CallPhase.Requesting)
        val result = resolveCallError(error("CALL_BUSY", requestId = "call_ulid_9"), requesting)

        assertTrue(result.shouldConclude)
        assertEquals("对方正在通话中，请稍后再试", result.message)
    }

    @Test
    fun `late terminal frame from previous call does not conclude pending outgoing call`() {
        // 兜底必须有边界：CALL_NOT_IN_PROGRESS 可能是上一次通话的迟到/重放帧，
        // 不能让它把刚发起的新通话收敛掉；已进入 Ringing 也不再走兜底。
        val requesting = call(callId = "call_temp_1", phase = CallPhase.Requesting)
        assertFalse(
            resolveCallError(error("CALL_NOT_IN_PROGRESS", requestId = "call_ulid_9"), requesting)
                .shouldConclude,
        )

        val ringing = call(callId = "call_temp_1", phase = CallPhase.Ringing)
        assertFalse(resolveCallError(error("CALL_BUSY", requestId = "call_ulid_9"), ringing).shouldConclude)
    }
}
