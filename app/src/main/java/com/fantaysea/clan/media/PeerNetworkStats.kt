package com.fantaysea.clan.media

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 双方通过 DataChannel 互报的对端网络指标。
 *
 * 只携带该侧自身观测到的链路数值，不包含 fps（帧率是控制端本地接收侧观测）。
 */
@Serializable
internal data class PeerNetworkStats(
    val rttMs: Double? = null,
    val jitterMs: Double? = null,
    /** 0..1；发送侧已把 fractionLost 与视频帧丢弃率兜底合并。 */
    val lossFraction: Double? = null,
    val qualityLimitationReason: String? = null,
)

internal object PeerNetworkStatsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(stats: PeerNetworkStats): String =
        json.encodeToString(PeerNetworkStats.serializer(), stats)

    fun decode(text: String): PeerNetworkStats? =
        runCatching { json.decodeFromString(PeerNetworkStats.serializer(), text) }.getOrNull()
}

/**
 * 转成可传输的对端指标。
 *
 * 控制端是纯接收方，没有 remote-inbound-rtp，`fractionLost` 通常为空；
 * 此时用 inbound-rtp 的视频帧丢弃比例兜底，避免对端网络质量缺一项判据。
 */
internal fun WebRtcStatsProbe.StatsSnapshot.toPeerNetworkStats(): PeerNetworkStats =
    PeerNetworkStats(
        rttMs = rttMs,
        jitterMs = jitterMs,
        lossFraction = fractionLost ?: frameLossRatio(),
        qualityLimitationReason = qualityLimitationReason,
    )

private fun WebRtcStatsProbe.StatsSnapshot.frameLossRatio(): Double? {
    val received = framesReceived ?: return null
    val dropped = framesDropped ?: return null
    val total = received + dropped
    if (total <= 0L) return null
    return dropped.toDouble() / total
}
