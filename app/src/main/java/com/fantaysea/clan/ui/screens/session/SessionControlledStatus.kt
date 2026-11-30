package com.fantaysea.clan.ui.screens.session

import com.fantaysea.clan.data.model.SessionStatus

/**
 * 被控端横幅的语义色调：PENDING 表示仍在建立控制连接，ACTIVE 表示服务端已确认。
 */
internal enum class ControlledBannerTone { PENDING, ACTIVE }

/**
 * 被控端横幅文案。
 *
 * 只有服务端确认 CONNECTED 后才说「正在被控制」；CONNECTING 阶段必须明确是「正在建立」，
 * 否则会出现「被控端已显示被控制、控制端还停在连接中」的误导性不一致。
 */
internal fun controlledBannerText(controllerName: String, status: SessionStatus): String =
    if (status == SessionStatus.CONNECTED) {
        "正在被「$controllerName」控制"
    } else {
        "「$controllerName」正在建立控制连接…"
    }

internal fun controlledBannerTone(status: SessionStatus): ControlledBannerTone =
    if (status == SessionStatus.CONNECTED) ControlledBannerTone.ACTIVE else ControlledBannerTone.PENDING

/** 页面主标题：建立阶段用进行时，避免与服务端状态不一致。 */
internal fun controlledTitle(status: SessionStatus): String =
    if (status == SessionStatus.CONNECTED) "屏幕共享中" else "正在建立屏幕共享…"
