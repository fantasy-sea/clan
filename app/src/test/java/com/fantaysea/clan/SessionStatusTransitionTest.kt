package com.fantaysea.clan

import com.fantaysea.clan.data.model.SessionStatus
import com.fantaysea.clan.data.model.applySessionStarted
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionStatusTransitionTest {

    @Test
    fun `session started never downgrades connected`() {
        assertEquals(SessionStatus.CONNECTED, SessionStatus.CONNECTED.applySessionStarted())
    }

    @Test
    fun `session started moves establishing states to connecting`() {
        assertEquals(SessionStatus.CONNECTING, SessionStatus.REQUESTING.applySessionStarted())
        assertEquals(SessionStatus.CONNECTING, SessionStatus.CONNECTING.applySessionStarted())
    }

    @Test
    fun `session started does not resurrect terminal states`() {
        listOf(SessionStatus.REJECTED, SessionStatus.ENDED, SessionStatus.FAILED).forEach { status ->
            assertEquals(status, status.applySessionStarted())
        }
    }
}
