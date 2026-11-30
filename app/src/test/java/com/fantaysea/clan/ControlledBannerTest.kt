package com.fantaysea.clan

import com.fantaysea.clan.data.model.SessionStatus
import com.fantaysea.clan.ui.screens.session.ControlledBannerTone
import com.fantaysea.clan.ui.screens.session.controlledBannerText
import com.fantaysea.clan.ui.screens.session.controlledBannerTone
import com.fantaysea.clan.ui.screens.session.controlledTitle
import org.junit.Assert.assertEquals
import org.junit.Test

class ControlledBannerTest {

    @Test
    fun `connecting banner announces establishment instead of control`() {
        assertEquals(
            "「妈妈的手机」正在建立控制连接…",
            controlledBannerText("妈妈的手机", SessionStatus.CONNECTING),
        )
        assertEquals(ControlledBannerTone.PENDING, controlledBannerTone(SessionStatus.CONNECTING))
        assertEquals("正在建立屏幕共享…", controlledTitle(SessionStatus.CONNECTING))
    }

    @Test
    fun `connected banner announces active control`() {
        assertEquals(
            "正在被「妈妈的手机」控制",
            controlledBannerText("妈妈的手机", SessionStatus.CONNECTED),
        )
        assertEquals(ControlledBannerTone.ACTIVE, controlledBannerTone(SessionStatus.CONNECTED))
        assertEquals("屏幕共享中", controlledTitle(SessionStatus.CONNECTED))
    }
}
