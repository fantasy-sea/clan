package com.fantaysea.clan

import com.fantaysea.clan.media.PeerNetworkStats
import com.fantaysea.clan.media.PeerNetworkStatsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PeerNetworkStatsCodecTest {

    @Test
    fun `roundtrip keeps all values`() {
        val stats = PeerNetworkStats(
            rttMs = 42.5,
            jitterMs = 6.25,
            lossFraction = 0.012,
            qualityLimitationReason = "bandwidth",
        )

        assertEquals(stats, PeerNetworkStatsCodec.decode(PeerNetworkStatsCodec.encode(stats)))
    }

    @Test
    fun `roundtrip keeps empty stats`() {
        assertEquals(
            PeerNetworkStats(),
            PeerNetworkStatsCodec.decode(PeerNetworkStatsCodec.encode(PeerNetworkStats())),
        )
    }

    @Test
    fun `unknown fields are ignored`() {
        val decoded = PeerNetworkStatsCodec.decode("""{"rttMs":42.0,"futureField":true}""")

        assertEquals(PeerNetworkStats(rttMs = 42.0), decoded)
    }

    @Test
    fun `malformed payload decodes to null`() {
        assertNull(PeerNetworkStatsCodec.decode("not json"))
        assertNull(PeerNetworkStatsCodec.decode(""))
    }
}
