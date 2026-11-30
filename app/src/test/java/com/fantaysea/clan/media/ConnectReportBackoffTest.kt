package com.fantaysea.clan.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectReportBackoffTest {

    @Test
    fun `delays follow the fixed retry budget`() {
        assertEquals(
            listOf(0L, 2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 50_000L),
            (0..6).map { ConnectReportBackoff.delayFor(it) },
        )
        assertNull(ConnectReportBackoff.delayFor(7))
    }

    @Test
    fun `total budget stays below the server connect ttl`() {
        assertTrue(ConnectReportBackoff.totalMs < ConnectReportBackoff.SERVER_CONNECT_TTL_MS)
    }
}
