package com.fantaysea.clan.media

import android.util.Log
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import org.webrtc.RTCStats
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport

/**
 * 周期性采集 WebRTC getStats 的延迟观测点，用于区分瓶颈位于采集/编码、网络还是解码/渲染。
 *
 * 设计约束：
 * - PeerConnection.getStats() 在 libwebrtc 内部把采集投递到 signaling 线程，可从任意线程安全调用；
 *   回调 onStatsDelivered 在 WebRTC 内部线程触发，本类只做解析与 StateFlow 写入（均线程安全），
 *   不触碰其他 org.webrtc 对象，因此无需与 WebRtcManager.webRtcExecutor 串行化。
 * - M150 的 Java stats API 是通用 [RTCStats] + getMembers() Map（W3C camelCase 字段名），
 *   没有旧版的 InboundRtpStreamStats 等强类型子类，故统一按字符串 key 读取。
 * - 日志只输出聚合数值，**不打印** candidate 地址、SDP、TURN 凭据等敏感信息。
 *
 * 采样字段（按 stat.type 过滤）：
 * - inbound-rtp：jitter、packetsLost、framesPerSecond、frameWidth/Height、totalDecodeTime、
 *   jitterBufferDelay/jitterBufferEmittedCount（**抖动缓冲每帧平均驻留**）、framesReceived/
 *   framesDecoded/framesDropped、freezeCount/totalFreezesDuration、nackCount/pliCount
 * - outbound-rtp：framesEncoded、totalEncodeTime、bytesSent、totalPacketSendDelay/packetsSent
 *   （**发送队列平均排队时间**）、retransmittedPacketsSent、qpSum/qpSum 均值
 * - remote-inbound-rtp：roundTripTime、fractionLost、jitter
 * - candidate-pair：currentRoundTripTime、state、nominated、localCandidateId/remoteCandidateId
 * - local-candidate / remote-candidate：candidateType、protocol（仅类型，不含地址）
 *
 * 其中 `jbd`（抖动缓冲）与 `sendQ`（发送排队）是本类最关键的两个维护延迟指标：
 * 前者说明“帧到了但被压着不放”，后者说明“采集/编码端在排队等待发送”。
 */
class WebRtcStatsProbe(
    private val scope: CoroutineScope,
    private val pcProvider: () -> PeerConnection?,
    private val roleName: () -> String,
) {
    private var job: Job? = null

    private val _snapshot = MutableStateFlow(StatsSnapshot())
    val snapshot: StateFlow<StatsSnapshot> = _snapshot.asStateFlow()

    /** 进程内累计的帧到达间隔样本，用于 P50/P95；只在回调线程写。 */
    private val frameIntervalsMs = ArrayList<Long>(MAX_INTERVAL_SAMPLES)

    /**
     * 记录一次远端帧到达间隔（ms）。由 VideoSink.onFrame 调用。
     * 采样上限 [MAX_INTERVAL_SAMPLES]，超出后丢弃首半，避免无界增长。
     */
    fun recordFrameInterval(intervalMs: Long) {
        if (intervalMs <= 0 || intervalMs > 10_000) return
        synchronized(frameIntervalsMs) {
            if (frameIntervalsMs.size >= MAX_INTERVAL_SAMPLES) {
                frameIntervalsMs.subList(0, MAX_INTERVAL_SAMPLES / 2).clear()
            }
            frameIntervalsMs.add(intervalMs)
        }
    }

    fun resetFrameIntervals() {
        synchronized(frameIntervalsMs) { frameIntervalsMs.clear() }
    }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                val pc = pcProvider()
                if (pc == null) {
                    delay(WebRtcConfig.STATS_SAMPLE_INTERVAL_MS)
                    continue
                }
                runCatching {
                    pc.getStats(object : RTCStatsCollectorCallback {
                        override fun onStatsDelivered(report: RTCStatsReport) {
                            val snap = parse(report)
                            _snapshot.value = snap
                            Log.i(TAG, format(snap))
                        }
                    })
                }.onFailure { error ->
                    // getStats 偶发失败不应中断会话；限流日志避免刷屏。
                    if (lastGetStatsErrorAtMs == 0L ||
                        System.currentTimeMillis() - lastGetStatsErrorAtMs > ERROR_LOG_INTERVAL_MS
                    ) {
                        lastGetStatsErrorAtMs = System.currentTimeMillis()
                        Log.w(TAG, "getStats failed: ${error.message}")
                    }
                }
                delay(WebRtcConfig.STATS_SAMPLE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private var lastGetStatsErrorAtMs = 0L

    private fun parse(report: RTCStatsReport): StatsSnapshot {
        val all = report.statsMap.values
        var rttMs: Double? = null
        var fractionLost: Double? = null
        var jitterMs: Double? = null
        var fps: Double? = null
        var frameWidth: Long? = null
        var frameHeight: Long? = null
        var decodeMs: Double? = null
        var encodeMs: Double? = null
        var framesEncoded: Long? = null
        var bytesSent: Long? = null
        var jitterBufferMs: Double? = null
        var framesReceived: Long? = null
        var framesDropped: Long? = null
        var freezeCount: Long? = null
        var freezeSec: Double? = null
        var sendQueueMs: Double? = null
        var packetsSent: Long? = null
        var retransmitted: Long? = null
        var avgQp: Double? = null
        var candidateType: String? = null
        var protocol: String? = null
        var pairState: String? = null

        for (stat in all) {
            when (stat.type) {
                "inbound-rtp" -> {
                    if (isVideo(stat) || jitterMs == null) {
                        jitterMs = num(stat, "jitter")?.times(1000.0) ?: jitterMs
                        fps = num(stat, "framesPerSecond") ?: fps
                        frameWidth = integral(stat, "frameWidth") ?: frameWidth
                        frameHeight = integral(stat, "frameHeight") ?: frameHeight
                        num(stat, "totalDecodeTime")?.let { decodeMs = it }
                        framesReceived = integral(stat, "framesReceived") ?: framesReceived
                        framesDropped = integral(stat, "framesDropped") ?: framesDropped
                        freezeCount = integral(stat, "freezeCount") ?: freezeCount
                        num(stat, "totalFreezesDuration")?.let { freezeSec = it }
                        // jitterBufferDelay 单位秒，除以溢出帧数得到每帧平均驻留时间。
                        val jbd = num(stat, "jitterBufferDelay")
                        val emitted = num(stat, "jitterBufferEmittedCount")
                        if (jbd != null && emitted != null && emitted > 0) {
                            jitterBufferMs = jbd / emitted * 1000.0
                        }
                    }
                }

                "remote-inbound-rtp" -> {
                    rttMs = num(stat, "roundTripTime")?.times(1000.0) ?: rttMs
                    fractionLost = num(stat, "fractionLost") ?: fractionLost
                }

                "outbound-rtp" -> {
                    if (isVideo(stat) || framesEncoded == null) {
                        framesEncoded = integral(stat, "framesEncoded") ?: framesEncoded
                        num(stat, "totalEncodeTime")?.let { encodeMs = it }
                        bytesSent = integral(stat, "bytesSent") ?: bytesSent
                        packetsSent = integral(stat, "packetsSent") ?: packetsSent
                        retransmitted = integral(stat, "retransmittedPacketsSent") ?: retransmitted
                        // totalPacketSendDelay 单位秒/包，即包在 pacer 发送队列中的平均排队时间。
                        val sendDelay = num(stat, "totalPacketSendDelay")
                        val sent = num(stat, "packetsSent")
                        if (sendDelay != null && sent != null && sent > 0) {
                            sendQueueMs = sendDelay / sent * 1000.0
                        }
                        val qpSum = num(stat, "qpSum")
                        val encoded = num(stat, "framesEncoded")
                        if (qpSum != null && encoded != null && encoded > 0) {
                            avgQp = qpSum / encoded
                        }
                    }
                }

                "candidate-pair" -> {
                    val nominated = bool(stat, "nominated") == true
                    val selected = num(stat, "currentRoundTripTime") != null
                    if ((nominated || selected) && pairState == null) {
                        rttMs = num(stat, "currentRoundTripTime")?.times(1000.0) ?: rttMs
                        pairState = str(stat, "state")
                        val remoteId = str(stat, "remoteCandidateId")
                        if (remoteId != null) {
                            val remote = report.statsMap[remoteId]
                            if (remote != null) {
                                candidateType = str(remote, "candidateType")
                                protocol = str(remote, "protocol")
                            }
                        }
                    }
                }
            }
        }

        // totalDecodeTime / totalEncodeTime 是累计秒数，单次采样无法直接得到每帧耗时，
        // 这里仅透传累计值，UI/日志标注为 total 以免误读；每帧耗时需用相邻两次差值/帧数差计算。
        val (p50, p95) = frameIntervalPercentiles()

        return StatsSnapshot(
            role = roleName(),
            rttMs = rttMs,
            jitterMs = jitterMs,
            fps = fps,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            totalDecodeSec = decodeMs,
            totalEncodeSec = encodeMs,
            framesEncoded = framesEncoded,
            bytesSent = bytesSent,
            fractionLost = fractionLost,
            candidateType = candidateType,
            protocol = protocol,
            pairState = pairState,
            frameIntervalP50Ms = p50,
            frameIntervalP95Ms = p95,
            jitterBufferMs = jitterBufferMs,
            framesReceived = framesReceived,
            framesDropped = framesDropped,
            freezeCount = freezeCount,
            freezeSec = freezeSec,
            sendQueueMs = sendQueueMs,
            packetsSent = packetsSent,
            retransmittedPackets = retransmitted,
            avgQp = avgQp,
        )
    }

    private fun frameIntervalPercentiles(): Pair<Long?, Long?> {
        val sample = synchronized(frameIntervalsMs) { frameIntervalsMs.toLongArray() }
        if (sample.isEmpty()) return null to null
        sample.sort()
        val p50 = sample[(sample.size * 0.50).toInt().coerceIn(sample.indices)]
        val p95 = sample[(sample.size * 0.95).toInt().coerceIn(sample.indices)]
        return p50 to p95
    }

    private fun isVideo(stat: RTCStats): Boolean {
        val kind = str(stat, "kind")
        val mediaType = str(stat, "mediaType")
        return kind == "video" || mediaType == "video"
    }

    private fun num(stat: RTCStats, key: String): Double? = when (val v = stat.members[key]) {
        is Number -> v.toDouble()
        else -> null
    }

    private fun integral(stat: RTCStats, key: String): Long? = when (val v = stat.members[key]) {
        is Number -> v.toLong()
        else -> null
    }

    private fun bool(stat: RTCStats, key: String): Boolean? = stat.members[key] as? Boolean

    private fun str(stat: RTCStats, key: String): String? = stat.members[key] as? String

    private fun format(s: StatsSnapshot): String {
        val l = Locale.US
        return buildString {
            append("[ClanStats] role=").append(s.role)
            append(" rtt=").append(fmtMs(s.rttMs, l))
            append(" jitter=").append(fmtMs(s.jitterMs, l))
            append(" fps=").append(s.fps?.let { String.format(l, "%.1f", it) } ?: "-")
            append(" lost=").append(
                s.fractionLost?.let { String.format(l, "%.2f%%", it * 100) } ?: "-",
            )
            if (s.frameWidth != null && s.frameHeight != null) {
                append(" size=").append(s.frameWidth).append('x').append(s.frameHeight)
            }
            append(" totalDec=").append(fmtSec(s.totalDecodeSec, l))
            append(" totalEnc=").append(fmtSec(s.totalEncodeSec, l))
            append(" encFrames=").append(s.framesEncoded?.toString() ?: "-")
            append(" sentKB=").append(s.bytesSent?.let { String.format(l, "%.0f", it / 1024.0) } ?: "-")
            append(" frameP50=").append(s.frameIntervalP50Ms?.toString() ?: "-")
            append("ms frameP95=").append(s.frameIntervalP95Ms?.toString() ?: "-").append("ms")
            // 两个关键维护延迟：jbd=接收侧缓冲，sendQ=发送侧排队。
            append(" jbd=").append(fmtMs(s.jitterBufferMs, l))
            append(" sendQ=").append(fmtMs(s.sendQueueMs, l))
            s.framesReceived?.let { rcv ->
                val dropped = s.framesDropped ?: 0L
                val total = rcv + dropped
                if (total > 0) {
                    append(" drop=")
                        .append(String.format(l, "%.2f%%", dropped * 100.0 / total))
                }
                append(" rcv=").append(rcv)
            }
            s.freezeCount?.let { append(" freeze=").append(it) }
            s.avgQp?.let { append(" qp=").append(String.format(l, "%.0f", it)) }
            s.retransmittedPackets?.let { if (it > 0) append(" rtx=").append(it) }
            append(" pair=").append(s.candidateType ?: "-").append('/').append(s.protocol ?: "-")
            if (s.pairState != null) append(" state=").append(s.pairState)
        }
    }

    private fun fmtMs(v: Double?, l: Locale): String =
        v?.let { String.format(l, "%.1fms", it) } ?: "-"

    private fun fmtSec(v: Double?, l: Locale): String =
        v?.let { String.format(l, "%.1fs", it) } ?: "-"

    /** 单次采样快照，全部字段可空：不同角色、不同 SDK 版本提供的字段不一致。 */
    data class StatsSnapshot(
        val role: String = "",
        val rttMs: Double? = null,
        val jitterMs: Double? = null,
        val fps: Double? = null,
        val frameWidth: Long? = null,
        val frameHeight: Long? = null,
        /** inbound-rtp.totalDecodeTime：累计解码秒数（非每帧耗时）。 */
        val totalDecodeSec: Double? = null,
        /** outbound-rtp.totalEncodeTime：累计编码秒数（非每帧耗时）。 */
        val totalEncodeSec: Double? = null,
        val framesEncoded: Long? = null,
        val bytesSent: Long? = null,
        val fractionLost: Double? = null,
        val candidateType: String? = null,
        val protocol: String? = null,
        val pairState: String? = null,
        val frameIntervalP50Ms: Long? = null,
        val frameIntervalP95Ms: Long? = null,
        /** inbound-rtp 抖动缓冲每帧平均驻留（ms）；帧到了但被压着不放的时长。 */
        val jitterBufferMs: Double? = null,
        val framesReceived: Long? = null,
        val framesDropped: Long? = null,
        val freezeCount: Long? = null,
        val freezeSec: Double? = null,
        /** outbound-rtp 每包平均发送排队时间（ms）；采集/编码端的排队积压。 */
        val sendQueueMs: Double? = null,
        val packetsSent: Long? = null,
        val retransmittedPackets: Long? = null,
        val avgQp: Double? = null,
    )

    private companion object {
        const val TAG = "ClanStats"
        const val MAX_INTERVAL_SAMPLES = 512
        const val ERROR_LOG_INTERVAL_MS = 10_000L
    }
}
