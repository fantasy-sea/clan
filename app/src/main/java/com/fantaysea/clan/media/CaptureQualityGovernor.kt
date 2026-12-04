package com.fantaysea.clan.media

/**
 * 发送侧自适应画质阶梯的决策器。
 *
 * 每隔 [WebRtcConfig.STATS_SAMPLE_INTERVAL_MS] 接收一次发送侧指标，输出当前应使用的
 * 采集长边与目标帧率。纯 Kotlin、无 Android/WebRTC 依赖，可直接单测；调用方负责把
 * [Decision] 应用到 `VideoSource.adaptOutputFormat` 与 `RtpSender` 参数。
 *
 * 策略（优先级：帧率 > 延迟 > 清晰度）：
 * - 降档：连续 [WebRtcConfig.QUALITY_DOWN_STREAK] 次「帧率不足且受 cpu/bandwidth 限制」，
 *   或连续两次发送排队超过 [WebRtcConfig.QUALITY_DOWN_SEND_QUEUE_MS]；
 * - 静止画面：limit=none 的低帧率视为屏幕没有变化，不计入降档；
 * - 兜底：已降到最低档仍受限时，目标帧率降到 [WebRtcConfig.QUALITY_FALLBACK_FPS]；
 * - 回升：连续 [WebRtcConfig.QUALITY_UP_STABLE_MS] 保持 limit=none、帧率达标、队列空闲，
 *   且距上次回升超过 [WebRtcConfig.QUALITY_UP_COOLDOWN_MS]，每会话最多回升
 *   [WebRtcConfig.QUALITY_MAX_UP_STEPS] 档。
 */
class CaptureQualityGovernor(
    private val ladder: IntArray = WebRtcConfig.CAPTURE_LONG_SIDE_LADDER,
    initialIndex: Int = WebRtcConfig.DEFAULT_CAPTURE_LONG_SIDE_INDEX,
    private val captureFps: Int = WebRtcConfig.CAPTURE_FPS,
) {

    /** 一次采样后的期望档位；两个字段可直接下发给采集与编码。 */
    data class Decision(val longSide: Int, val targetFps: Int)

    private var index = initialIndex.coerceIn(ladder.indices)
    private var targetFps = captureFps

    /** 两类压力各自累计，避免「一次掉帧 + 一次排队」这种混合证据误触发降档。 */
    private var lowFpsStreak = 0
    private var congestionStreak = 0

    /** 连续稳定窗口的起点；-1 表示当前不处于稳定窗口。 */
    private var stableSinceMs = -1L
    private var lastUpgradeAtMs = -1L
    private var upgradeCount = 0

    val currentLongSide: Int
        get() = ladder[index]

    val currentTargetFps: Int
        get() = targetFps

    /**
     * 输入一次发送侧采样，返回更新后的期望档位。
     *
     * @param nowMs 单调时钟（elapsedRealtime），只用于计算持续时长
     * @param outFps 发送侧实际编码帧率（framesEncoded 相邻采样差分）
     * @param qualityLimitationReason outbound-rtp.qualityLimitationReason：none/cpu/bandwidth/other
     * @param sendQueueMs outbound-rtp 每包平均发送排队时间；为空表示无法判断积压
     */
    fun onSample(
        nowMs: Long,
        outFps: Double,
        qualityLimitationReason: String?,
        sendQueueMs: Double?,
    ): Decision {
        val reason = qualityLimitationReason?.lowercase()
        val limitedByCpuOrBandwidth = reason == "cpu" || reason == "bandwidth"
        val congested = sendQueueMs != null && sendQueueMs > WebRtcConfig.QUALITY_DOWN_SEND_QUEUE_MS
        val lowFps = outFps < WebRtcConfig.QUALITY_DOWN_FPS

        if ((lowFps && limitedByCpuOrBandwidth) || congested) {
            stableSinceMs = -1L
        }
        lowFpsStreak = if (lowFps && limitedByCpuOrBandwidth) lowFpsStreak + 1 else 0
        congestionStreak = if (congested) congestionStreak + 1 else 0
        if (lowFpsStreak >= WebRtcConfig.QUALITY_DOWN_STREAK ||
            congestionStreak >= WebRtcConfig.QUALITY_DOWN_STREAK
        ) {
            lowFpsStreak = 0
            congestionStreak = 0
            stableSinceMs = -1L
            downgrade()
            return decision()
        }

        // limit=none 的低帧率只说明画面静止，不能当作“已经稳定到可以升档”。
        // 回升门槛跟随当前目标帧率：兜底到 30fps 后，30fps 本身就是达标值，
        // 否则固定的 54fps 会让兜底状态永远无法恢复。
        val requiredUpFps = minOf(WebRtcConfig.QUALITY_UP_FPS, targetFps * 0.9)
        val stable = !limitedByCpuOrBandwidth &&
            outFps >= requiredUpFps &&
            (sendQueueMs == null || sendQueueMs < WebRtcConfig.QUALITY_UP_SEND_QUEUE_MS)
        if (!stable) {
            stableSinceMs = -1L
            return decision()
        }
        if (stableSinceMs < 0L) {
            stableSinceMs = nowMs
            return decision()
        }
        val cooledDown = lastUpgradeAtMs < 0L ||
            nowMs - lastUpgradeAtMs >= WebRtcConfig.QUALITY_UP_COOLDOWN_MS
        if (nowMs - stableSinceMs < WebRtcConfig.QUALITY_UP_STABLE_MS ||
            upgradeCount >= WebRtcConfig.QUALITY_MAX_UP_STEPS ||
            !cooledDown
        ) {
            return decision()
        }
        upgrade()
        upgradeCount++
        lastUpgradeAtMs = nowMs
        stableSinceMs = nowMs
        return decision()
    }

    private fun downgrade() {
        when {
            index > 0 -> index--
            targetFps > WebRtcConfig.QUALITY_FALLBACK_FPS ->
                targetFps = WebRtcConfig.QUALITY_FALLBACK_FPS
        }
    }

    private fun upgrade() {
        when {
            // 最低档降过帧率时先恢复帧率，再考虑提升清晰度。
            targetFps < captureFps -> targetFps = captureFps
            index < ladder.lastIndex -> index++
        }
    }

    private fun decision() = Decision(longSide = ladder[index], targetFps = targetFps)
}
