package com.fantaysea.clan.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归测试：协商超时只在传输可用时计时，断连不得误报"通话建立失败"。
 */
class NegotiationBudgetTest {
    private var nowMs = 0L
    private fun budget(timeoutMs: Long = 20_000L, hardCapMs: Long = 60_000L) =
        NegotiationBudget(timeoutMs, hardCapMs) { nowMs }

    @Test
    fun `connected throughout expires exactly at timeout`() {
        val budget = budget()
        budget.start()

        nowMs = 19_999L
        assertFalse(budget.remainingMs() == 0L)
        nowMs = 20_000L
        assertEquals(0L, budget.remainingMs())
        assertFalse(budget.hardExpired())
    }

    @Test
    fun `disconnected time is frozen and resumed with remaining budget`() {
        val budget = budget()
        budget.start()

        nowMs = 5_000L
        budget.pause()
        nowMs = 30_000L // 断连 25 秒，超过单次超时阈值
        assertEquals(15_000L, budget.remainingMs())
        assertFalse(budget.hardExpired())

        budget.resume()
        nowMs = 40_000L
        assertEquals(5_000L, budget.remainingMs())
        nowMs = 45_000L
        assertEquals(0L, budget.remainingMs())
    }

    @Test
    fun `hard cap still concludes call when transport never recovers`() {
        val budget = budget()
        budget.start()
        nowMs = 1_000L
        budget.pause()

        nowMs = 59_999L
        assertFalse(budget.hardExpired())
        nowMs = 60_000L
        assertTrue(budget.hardExpired())
    }

    @Test
    fun `resume after hard cap does not restart countdown`() {
        val budget = budget()
        budget.start()
        nowMs = 61_000L
        budget.resume()

        assertEquals(0L, budget.remainingMs())
        assertTrue(budget.hardExpired())
    }

    @Test
    fun `start resets previous budget and hard cap`() {
        val budget = budget()
        budget.start()
        nowMs = 30_000L
        budget.pause()

        budget.start()
        assertEquals(20_000L, budget.remainingMs())
        assertFalse(budget.hardExpired())
    }
}
