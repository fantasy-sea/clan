package com.fantaysea.clan.media

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureQualityGovernorTest {

    private val ladder = intArrayOf(600, 720, 900, 1080, 1280, 1440, 1600)

    private fun newGovernor(startIndex: Int = WebRtcConfig.DEFAULT_CAPTURE_LONG_SIDE_INDEX) =
        CaptureQualityGovernor(ladder = ladder, initialIndex = startIndex, captureFps = 60)

    @Test
    fun `starts at 1280 with 60fps`() {
        val governor = newGovernor()
        assertEquals(1280, governor.currentLongSide)
        assertEquals(60, governor.currentTargetFps)
    }

    @Test
    fun `cpu or bandwidth limited low fps downgrades after two samples`() {
        val governor = newGovernor()
        val first = governor.onSample(
            nowMs = 1_000L,
            outFps = 40.0,
            qualityLimitationReason = "cpu",
            sendQueueMs = 5.0,
        )
        assertEquals(1280, first.longSide)
        val second = governor.onSample(
            nowMs = 3_000L,
            outFps = 38.0,
            qualityLimitationReason = "bandwidth",
            sendQueueMs = 5.0,
        )
        // 降档后仍保持 60fps：带宽不足时优先牺牲清晰度。
        assertEquals(1080, second.longSide)
        assertEquals(60, second.targetFps)
    }

    @Test
    fun `static screen with no limitation is never downgraded`() {
        val governor = newGovernor()
        repeat(10) { index ->
            val decision = governor.onSample(
                nowMs = index * 2_000L,
                outFps = 0.0,
                qualityLimitationReason = "none",
                sendQueueMs = 1.0,
            )
            assertEquals(1280, decision.longSide)
            assertEquals(60, decision.targetFps)
        }
    }

    @Test
    fun `send queue backlog downgrades without low fps`() {
        val governor = newGovernor()
        governor.onSample(
            nowMs = 1_000L,
            outFps = 60.0,
            qualityLimitationReason = "none",
            sendQueueMs = 45.0,
        )
        val decision = governor.onSample(
            nowMs = 3_000L,
            outFps = 60.0,
            qualityLimitationReason = "none",
            sendQueueMs = 42.0,
        )
        assertEquals(1080, decision.longSide)
    }

    @Test
    fun `falls back to 30fps only when the lowest level is still limited`() {
        val governor = newGovernor()
        var now = 0L
        // 1280 -> 1080 -> 900 -> 720 -> 600，每次降档需要连续两次受限采样。
        repeat(4) {
            now += 2_000L
            governor.onSample(now, outFps = 30.0, qualityLimitationReason = "cpu", sendQueueMs = 5.0)
            now += 2_000L
            governor.onSample(now, outFps = 30.0, qualityLimitationReason = "cpu", sendQueueMs = 5.0)
        }
        assertEquals(600, governor.currentLongSide)
        assertEquals(60, governor.currentTargetFps)

        now += 2_000L
        governor.onSample(now, outFps = 30.0, qualityLimitationReason = "cpu", sendQueueMs = 5.0)
        now += 2_000L
        val decision =
            governor.onSample(now, outFps = 30.0, qualityLimitationReason = "cpu", sendQueueMs = 5.0)
        assertEquals(600, decision.longSide)
        assertEquals(30, decision.targetFps)
    }

    @Test
    fun `recovers framerate after the 30fps fallback stays stable`() {
        val governor = newGovernor(startIndex = 0) // 最低档 600
        governor.onSample(1_000L, outFps = 25.0, qualityLimitationReason = "cpu", sendQueueMs = 5.0)
        val fallback = governor.onSample(
            nowMs = 3_000L,
            outFps = 25.0,
            qualityLimitationReason = "cpu",
            sendQueueMs = 5.0,
        )
        assertEquals(30, fallback.targetFps)

        governor.onSample(
            nowMs = 5_000L,
            outFps = 30.0,
            qualityLimitationReason = "none",
            sendQueueMs = 5.0,
        )
        val recovered = governor.onSample(
            nowMs = 65_000L,
            outFps = 30.0,
            qualityLimitationReason = "none",
            sendQueueMs = 5.0,
        )
        // 稳定窗口达标后先恢复 60fps，分辨率仍停在最低档。
        assertEquals(60, recovered.targetFps)
        assertEquals(600, recovered.longSide)
    }

    @Test
    fun `upgrades only after a full stable window`() {
        val governor = newGovernor(startIndex = 3) // 1080
        var decision = governor.onSample(
            nowMs = 0L,
            outFps = 60.0,
            qualityLimitationReason = "none",
            sendQueueMs = 5.0,
        )
        assertEquals(1080, decision.longSide)
        decision = governor.onSample(
            nowMs = 59_000L,
            outFps = 60.0,
            qualityLimitationReason = "none",
            sendQueueMs = 5.0,
        )
        assertEquals(1080, decision.longSide)
        decision = governor.onSample(
            nowMs = 60_000L,
            outFps = 60.0,
            qualityLimitationReason = "none",
            sendQueueMs = 5.0,
        )
        assertEquals(1280, decision.longSide)
    }

    @Test
    fun `upgrades are capped per session`() {
        val governor = newGovernor(startIndex = 2) // 900
        var now = 0L
        repeat(3) {
            governor.onSample(now, outFps = 60.0, qualityLimitationReason = "none", sendQueueMs = 5.0)
            now += 60_000L
            governor.onSample(now, outFps = 60.0, qualityLimitationReason = "none", sendQueueMs = 5.0)
        }
        // 每会话最多回升 2 档：900 -> 1080 -> 1280，第三次不再上探。
        assertEquals(1280, governor.currentLongSide)
    }
}
