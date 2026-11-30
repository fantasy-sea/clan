package com.fantaysea.clan.ui.screens.session

import com.fantaysea.clan.media.PeerNetworkStats
import com.fantaysea.clan.media.WebRtcStatsProbe
import com.fantaysea.clan.media.toPeerNetworkStats
import kotlin.math.roundToInt

/** 网络质量等级；ordinal 越大越差，判定时取各指标中的最差项。 */
internal enum class NetworkQuality { UNKNOWN, GOOD, FAIR, POOR }

// 阈值取整到常用体验拐点：RTT 100ms 内基本无感，250ms 起操作明显滞后；
// 丢包 1% 内对 H.264 屏幕流接近无损，5% 起会出现可见卡顿；抖动 30ms 内可被抖动缓冲吸收。
private const val RTT_GOOD_MAX_MS = 100.0
private const val RTT_FAIR_MAX_MS = 250.0
private const val LOSS_GOOD_MAX_FRACTION = 0.01
private const val LOSS_FAIR_MAX_FRACTION = 0.05
private const val JITTER_GOOD_MAX_MS = 30.0
private const val JITTER_FAIR_MAX_MS = 80.0

/**
 * 按延迟、丢包、抖动三项取最差等级；缺失/NaN/负值跳过，全部缺失返回 [NetworkQuality.UNKNOWN]。
 * 发送侧报告 bandwidth 受限时，三项都达标也最多给 FAIR（网络已被判定为瓶颈）。
 */
internal fun networkQualityOf(peer: PeerNetworkStats): NetworkQuality {
    val levels = listOfNotNull(
        levelOf(peer.rttMs, RTT_GOOD_MAX_MS, RTT_FAIR_MAX_MS),
        levelOf(peer.lossFraction, LOSS_GOOD_MAX_FRACTION, LOSS_FAIR_MAX_FRACTION),
        levelOf(peer.jitterMs, JITTER_GOOD_MAX_MS, JITTER_FAIR_MAX_MS),
    )
    val base = levels.maxByOrNull { it.ordinal } ?: return NetworkQuality.UNKNOWN
    return if (peer.qualityLimitationReason == "bandwidth" && base == NetworkQuality.GOOD) {
        NetworkQuality.FAIR
    } else {
        base
    }
}

internal fun networkQualityOf(snapshot: WebRtcStatsProbe.StatsSnapshot): NetworkQuality =
    networkQualityOf(snapshot.toPeerNetworkStats())

private fun levelOf(value: Double?, goodMax: Double, fairMax: Double): NetworkQuality? {
    val v = value?.takeIf { it.isFinite() && it >= 0 } ?: return null
    return when {
        v < goodMax -> NetworkQuality.GOOD
        v < fairMax -> NetworkQuality.FAIR
        else -> NetworkQuality.POOR
    }
}

internal fun qualityLabel(quality: NetworkQuality): String = when (quality) {
    NetworkQuality.UNKNOWN -> "检测中"
    NetworkQuality.GOOD -> "良好"
    NetworkQuality.FAIR -> "一般"
    NetworkQuality.POOR -> "较差"
}

internal fun formatFps(fps: Double?): String {
    val v = fps?.takeIf { it.isFinite() && it >= 0 } ?: return "—"
    return "${v.roundToInt()} fps"
}

internal fun formatLatencyMs(rttMs: Double?): String {
    val v = rttMs?.takeIf { it.isFinite() && it >= 0 } ?: return "—"
    return "${v.roundToInt()} ms"
}
