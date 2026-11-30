package com.fantaysea.clan

import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.media.RemoteVideoSize
import com.fantaysea.clan.media.RemoteVideoState
import com.fantaysea.clan.media.WebRtcState
import com.fantaysea.clan.ui.screens.session.ControlSessionUiState
import com.fantaysea.clan.ui.screens.session.ControlStatusPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSessionStatusTest {

    private val peer = Device(
        id = "dev_peer",
        deviceName = "妈妈的手机",
        platform = "ANDROID",
        model = "Pixel 8",
        androidVersion = "16",
        lastOnlineAt = null,
        createdAt = null,
    )
    private val videoSize = RemoteVideoSize(width = 1080, height = 2400)

    private fun mediaReadyButUnconfirmed() = ControlSessionUiState(
        peer = peer,
        connected = false,
        mediaState = WebRtcState.Connected,
        remoteVideoState = RemoteVideoState.Streaming,
        remoteVideoSize = videoSize,
    )

    @Test
    fun `media ready with unconfirmed session is surfaced instead of connecting`() {
        val state = mediaReadyButUnconfirmed()

        assertEquals(ControlStatusPhase.AWAITING_SESSION_CONFIRM, state.statusPhase)
        assertTrue(state.videoReady)
        assertTrue(state.mediaConnected)
        // 服务端未确认前仍锁定操作，避免发出必被拒绝的 CONTROL。
        assertFalse(state.canControl)
    }

    @Test
    fun `confirmed session with ready media is operable`() {
        val state = mediaReadyButUnconfirmed().copy(connected = true)

        assertEquals(ControlStatusPhase.READY, state.statusPhase)
        assertTrue(state.canControl)
    }

    @Test
    fun `session confirmed without video waits for the first frame`() {
        val state = ControlSessionUiState(
            peer = peer,
            connected = true,
            mediaState = WebRtcState.Connected,
            remoteVideoState = RemoteVideoState.WaitingFirstFrame,
        )

        assertEquals(ControlStatusPhase.SESSION_READY_NO_VIDEO, state.statusPhase)
        assertFalse(state.canControl)
    }

    @Test
    fun `negotiating media still reports connecting`() {
        val state = ControlSessionUiState(
            peer = peer,
            connected = false,
            mediaState = WebRtcState.Negotiating,
        )

        assertEquals(ControlStatusPhase.CONNECTING, state.statusPhase)
    }

    @Test
    fun `media failures take priority over ready phase`() {
        val failed = mediaReadyButUnconfirmed().copy(mediaState = WebRtcState.Failed("ice failed"))
        assertEquals(ControlStatusPhase.MEDIA_FAILED, failed.statusPhase)

        val reconnecting = mediaReadyButUnconfirmed().copy(mediaState = WebRtcState.Reconnecting)
        assertEquals(ControlStatusPhase.MEDIA_RECONNECTING, reconnecting.statusPhase)
    }

    @Test
    fun `stalled stream locks controls after session confirmation`() {
        val state = mediaReadyButUnconfirmed().copy(
            connected = true,
            remoteVideoState = RemoteVideoState.Stalled,
        )

        assertEquals(ControlStatusPhase.VIDEO_STALLED, state.statusPhase)
        assertFalse(state.canControl)
    }
}
