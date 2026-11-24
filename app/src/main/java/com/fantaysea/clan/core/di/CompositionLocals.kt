package com.fantaysea.clan.core.di

import androidx.compose.runtime.staticCompositionLocalOf
import com.fantaysea.clan.core.navigation.Navigator
import com.fantaysea.clan.core.navigation.NoOpNavigator
import com.fantaysea.clan.data.AppPreferences
import com.fantaysea.clan.data.model.Device
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.media.CallManager
import com.fantaysea.clan.media.ScreenCaptureManager
import com.fantaysea.clan.media.WebRtcManager
import com.fantaysea.clan.session.SessionTerminationCoordinator

//staticCompositionLocalOf 用于不常变化的、全局需要使用的变量（值发生变化时会追踪重组整个 Provider 的 content 范围）
//顶层变量用于声明不会变化、全局需要使用的变量
//compositionLocalOf 用于声明常变化、全局需要使用的变量（值发生变化时重组读取该值的相关位置）
val LocalAppPreferences = staticCompositionLocalOf<AppPreferences> {
    //这边声明的是默认值，当没有为staticCompositionLocalOf<AppPreferences> 提供实现时才会调用
    error("未提供本地存储实现")
}
val LocalClanRepository = staticCompositionLocalOf<ClanRepository> {
    error("无法使用")
}

/** 屏幕捕获授权存储：ShareScreen 与 ControlledSessionScreen 共享同一份一次性令牌。 */
val LocalScreenCaptureManager = staticCompositionLocalOf<ScreenCaptureManager> {
    error("未提供屏幕捕获管理器")
}

/** 应用级 WebRTC 媒体管理器：控制端渲染、被控端采集都通过它。 */
val LocalWebRtcManager = staticCompositionLocalOf<WebRtcManager> {
    error("未提供 WebRTC 管理器")
}

/** 语音通话总控：呼叫信令、音频轨与音频焦点的统一入口。 */
val LocalCallManager = staticCompositionLocalOf<CallManager> {
    error("未提供通话管理器")
}

/** 会话结束统一收口：所有结束入口与异常兜底都经由它。 */
val LocalSessionTerminationCoordinator = staticCompositionLocalOf<SessionTerminationCoordinator> {
    error("未提供会话结束协调器")
}

/**
 * 本机设备信息：由 [ClanRepository.self] 提供，初始化完成后才会有值。
 */
val LocalSelfDevice = staticCompositionLocalOf<Device?> { null }

/**
 * 全局导航入口: 由 AppNavigation 通过 CompositionLocalProvider 提供。
 *
 * 用 staticCompositionLocalOf 是因为提供的 Navigator 实例由 remember 缓存, 身份稳定不变;
 * 若以后需要暴露"当前目的地"这类会变化的值, 应改用 compositionLocalOf。
 */
val LocalNavigator = staticCompositionLocalOf<Navigator> { NoOpNavigator }

val EMPTY_FUNCTION = {}