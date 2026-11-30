package com.fantaysea.clan

import com.fantaysea.clan.media.PeerNetworkStats
import com.fantaysea.clan.media.WebRtcStatsProbe
import com.fantaysea.clan.media.toPeerNetworkStats
import com.fantaysea.clan.ui.screens.session.NetworkQuality
import com.fantaysea.clan.ui.screens.session.formatFps
import com.fantaysea.clan.ui.screens.session.formatLatencyMs
import com.fantaysea.clan.ui.screens.session.networkQualityOf
import com.fantaysea.clan.ui.screens.session.qualityLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionStatsTest {

    private fun quality(
        rtt: Double? = null,
        loss: Double? = null,
        jitter: Double? = null,
        limit: String? = null,
    ) = networkQualityOf(
        PeerNetworkStats(
            rttMs = rtt,
            lossFraction = loss,
            jitterMs = jitter,
            qualityLimitationReason = limit,
        )
    )

    @Test
    fun `empty stats are unknown`() {
        assertEquals(NetworkQuality.UNKNOWN, networkQualityOf(WebRtcStatsProbe.StatsSnapshot()))
        assertEquals("检测中", qualityLabel(NetworkQuality.UNKNOWN))
    }

    @Test
    fun `rtt thresholds use strict upper bounds`() {
        assertEquals(NetworkQuality.GOOD, quality(rtt = 60.0))
        assertEquals(NetworkQuality.FAIR, quality(rtt = 100.0))
        assertEquals(NetworkQuality.FAIR, quality(rtt = 249.9))
        assertEquals(NetworkQuality.POOR, quality(rtt = 250.0))
    }

    @Test
    fun `loss thresholds use strict upper bounds`() {
        assertEquals(NetworkQuality.GOOD, quality(loss = 0.005))
        assertEquals(NetworkQuality.FAIR, quality(loss = 0.01))
        assertEquals(NetworkQuality.FAIR, quality(loss = 0.049))
        assertEquals(NetworkQuality.POOR, quality(loss = 0.05))
    }

    @Test
    fun `jitter thresholds use strict upper bounds`() {
        assertEquals(NetworkQuality.GOOD, quality(jitter = 10.0))
        assertEquals(NetworkQuality.FAIR, quality(jitter = 30.0))
        assertEquals(NetworkQuality.POOR, quality(jitter = 80.0))
    }

    @Test
    fun `worst metric wins`() {
        assertEquals(NetworkQuality.POOR, quality(rtt = 60.0, loss = 0.08))
        assertEquals(NetworkQuality.FAIR, quality(loss = 0.03, jitter = 10.0))
    }

    @Test
    fun `bandwidth limitation caps good at fair`() {
        assertEquals(NetworkQuality.FAIR, quality(rtt = 40.0, limit = "bandwidth"))
        assertEquals(NetworkQuality.GOOD, quality(rtt = 40.0, limit = "cpu"))
        assertEquals(NetworkQuality.POOR, quality(loss = 0.2, limit = "bandwidth"))
    }

    @Test
    fun `invalid values are treated as missing`() {
        assertEquals(NetworkQuality.UNKNOWN, quality(rtt = Double.NaN, jitter = -1.0))
        assertEquals(NetworkQuality.GOOD, quality(rtt = Double.NaN, jitter = 10.0))
    }

    @Test
    fun `snapshot loss falls back to frame drop ratio`() {
        val snapshot = WebRtcStatsProbe.StatsSnapshot(
            rttMs = 40.0,
            framesReceived = 990,
            framesDropped = 10,
        )

        assertEquals(0.01, snapshot.toPeerNetworkStats().lossFraction!!, 1e-9)
        assertEquals(NetworkQuality.FAIR, networkQualityOf(snapshot))
    }

    @Test
    fun `fraction lost takes priority over frame drop fallback`() {
        val snapshot = WebRtcStatsProbe.StatsSnapshot(
            fractionLost = 0.003,
            framesReceived = 900,
            framesDropped = 100,
        )

        assertEquals(0.003, snapshot.toPeerNetworkStats().lossFraction!!, 1e-9)
        assertNull(WebRtcStatsProbe.StatsSnapshot().toPeerNetworkStats().lossFraction)
    }

    @Test
    fun `format helpers render placeholders for missing values`() {
        assertEquals("30 fps", formatFps(29.97))
        assertEquals("—", formatFps(null))
        assertEquals("42 ms", formatLatencyMs(42.4))
        assertEquals("—", formatLatencyMs(null))
        assertEquals("良好", qualityLabel(NetworkQuality.GOOD))
        assertEquals("一般", qualityLabel(NetworkQuality.FAIR))
        assertEquals("较差", qualityLabel(NetworkQuality.POOR))
    }
}
