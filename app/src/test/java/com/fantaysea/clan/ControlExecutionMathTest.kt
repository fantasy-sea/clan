package com.fantaysea.clan

import com.fantaysea.clan.data.model.ControlCommand
import com.fantaysea.clan.service.isCommandAllowedOnPackage
import com.fantaysea.clan.service.normalizedToScreenCoordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlExecutionMathTest {

    @Test
    fun `normalized edges map to the first and last pixel`() {
        assertEquals(0f, normalizedToScreenCoordinate(0.0, sizePx = 1_000), 0.001f)
        assertEquals(999f, normalizedToScreenCoordinate(1.0, sizePx = 1_000), 0.001f)
    }

    @Test
    fun `center maps to the middle of the screen`() {
        assertEquals(499.5f, normalizedToScreenCoordinate(0.5, sizePx = 1_000), 0.001f)
    }

    @Test
    fun `coordinates are clamped and offset is applied`() {
        assertEquals(10f, normalizedToScreenCoordinate(-1.0, sizePx = 1_000, offsetPx = 10), 0.001f)
        assertEquals(1_009f, normalizedToScreenCoordinate(2.0, sizePx = 1_000, offsetPx = 10), 0.001f)
    }

    @Test
    fun `degenerate size stays at the offset`() {
        assertEquals(7f, normalizedToScreenCoordinate(0.5, sizePx = 1, offsetPx = 7), 0.001f)
        assertEquals(7f, normalizedToScreenCoordinate(0.5, sizePx = 0, offsetPx = 7), 0.001f)
    }

    @Test
    fun `touch gestures are prohibited on app own package to protect local controls`() {
        val appPkg = "com.fantaysea.clan"
        // 自身界面禁止 Tap / Swipe
        assertFalse(isCommandAllowedOnPackage(ControlCommand.Tap(0.5, 0.5), appPkg, appPkg))
        assertFalse(isCommandAllowedOnPackage(ControlCommand.Swipe(0.1, 0.1, 0.9, 0.9, 300), appPkg, appPkg))

        // 自身界面允许全局导航键（Home / Back / Recents），供控制端返回桌面协助
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Home, appPkg, appPkg))
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Back, appPkg, appPkg))
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Recents, appPkg, appPkg))
    }

    @Test
    fun `all gestures are allowed on external packages and home screen`() {
        val appPkg = "com.fantaysea.clan"
        val launcherPkg = "com.android.launcher3"
        val thirdPartyPkg = "com.tencent.mm"

        assertTrue(isCommandAllowedOnPackage(ControlCommand.Tap(0.5, 0.5), launcherPkg, appPkg))
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Swipe(0.1, 0.1, 0.9, 0.9, 300), thirdPartyPkg, appPkg))
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Home, thirdPartyPkg, appPkg))

        // activePackage 为 null 时放行
        assertTrue(isCommandAllowedOnPackage(ControlCommand.Tap(0.5, 0.5), null, appPkg))
    }
}
