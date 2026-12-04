package com.fantaysea.clan.media

import android.os.SystemClock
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
import kotlin.time.Duration.Companion.milliseconds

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
 *   （**发送队列平均排队时间**）、retransmittedPacketsSent、qpSum/qpSum 均值、
 *   availableOutgoingBitrate（带宽估计）、targetBitrate（目标码率）、qualityLimitationReason
 *   （质量受限原因：none/bandwidth/cpu）、frameWidth/Height（发送侧分辨率，用于观察降级）；
 *   另由 framesEncoded 相邻差分求出 outFps（发送帧率，供自适应画质阶梯使用）
 * - codec：mimeType（实际视频编码，native so 无 codecName 字段）、hardware、powerEfficientEncoder；
 *   优先按 outbound-rtp.codecId 关联发送编码器，避免与接收侧 codec 混淆
 * - remote-inbound-rtp：roundTripTime、fractionLost、jitter
 * - candidate-pair：currentRoundTripTime、state、nominated、localCandidateId/remoteCandidateId
 * - local-candidate / remote-candidate：candidateType、protocol（仅类型，不含地址）
 *
 * 单帧编解码耗时（encMs/decMs）由相邻两次采样的累计值差值 ÷ 帧数差求得，见 [perFrameMs]。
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
     * 相邻两次采样的累计编/解码耗时与帧数。totalEncodeTime/totalDecodeTime 是累计秒数，
     * 单次采样读不到每帧耗时，必须用差值 ÷ 帧数差求得。仅在 getStats 回调线程读写。
     */
    private var prevEncodeSec: Double? = null
    private var prevEncodeFrames: Long? = null
    private var prevDecodeSec: Double? = null
    private var prevDecodeFrames: Long? = null

    /**
     * 上一次采样的发送累计帧数与采样时刻，用于求发送帧率。
     * 与 perFrameMs 的累计值一样，只在 getStats 回调线程读写。
     */
    private var prevOutboundFrames: Long? = null
    private var prevOutboundAtMs: Long? = null

    /**
     * 记录一次远端帧到达间隔（ms）。由 VideoSink.onFrame 调用。
     * 采样上限 [MAX_INTERVAL_SAMPLES]，超出后丢弃首半，避免无界增长。
     */
    fun recordFrameInterval(intervalMs: Long) {
        if (intervalMs !in 1..10_000) return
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
        // 重连后累计帧数可能已中断或重置，丢弃差分基准，避免首个采样算出错误的发送帧率。
        prevOutboundFrames = null
        prevOutboundAtMs = null
        job = scope.launch {
            while (isActive) {
                val pc = pcProvider()
                if (pc == null) {
                    delay(WebRtcConfig.STATS_SAMPLE_INTERVAL_MS.milliseconds)
                    continue
                }
                runCatching {
                    pc.getStats { report ->
                        val snap = parse(report)
                        _snapshot.value = snap
                        Log.i(TAG, format(snap))
                    }
                }.onFailure { error ->
                    // getStats 偶发失败不应中断会话；限流日志避免刷屏。
                    if (lastGetStatsErrorAtMs == 0L ||
                        System.currentTimeMillis() - lastGetStatsErrorAtMs > ERROR_LOG_INTERVAL_MS
                    ) {
                        lastGetStatsErrorAtMs = System.currentTimeMillis()
                        Log.w(TAG, "getStats failed: ${error.message}")
                    }
                }
                delay(WebRtcConfig.STATS_SAMPLE_INTERVAL_MS.milliseconds)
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
        var framesDecoded: Long? = null
        var framesDropped: Long? = null
        var freezeCount: Long? = null
        var freezeSec: Double? = null
        var sendQueueMs: Double? = null
        var packetsSent: Long? = null
        var retransmitted: Long? = null
        var avgQp: Double? = null
        var availableOutgoingBitrate: Double? = null
        var targetBitrate: Double? = null
        var qualityLimitationReason: String? = null
        var codecMimeType: String? = null
        var codecHardware: Boolean? = null
        var codecPowerEfficient: Boolean? = null
        var outboundCodecId: String? = null
        /** 兜底用的首个视频 codec；发送侧无法关联 codecId 时才使用。 */
        var firstVideoCodec: RTCStats? = null
        var outFps: Double? = null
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
                        framesDecoded = integral(stat, "framesDecoded") ?: framesDecoded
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
                        // 带宽估计与目标码率：区分"码率不足"与"CPU 受限"的核心字段。
                        availableOutgoingBitrate =
                            num(stat, "availableOutgoingBitrate") ?: availableOutgoingBitrate
                        targetBitrate = num(stat, "targetBitrate") ?: targetBitrate
                        qualityLimitationReason =
                            str(stat, "qualityLimitationReason") ?: qualityLimitationReason
                        // 被控端本地发送分辨率：inbound 只有控制端才有，发送侧降级必须看这里。
                        if (isVideo(stat)) {
                            frameWidth = integral(stat, "frameWidth") ?: frameWidth
                            frameHeight = integral(stat, "frameHeight") ?: frameHeight
                            outboundCodecId = str(stat, "codecId") ?: outboundCodecId
                        }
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

                "codec" -> {
                    // M150 native so 中无 codecName 字段，codec 实际名称只能通过 codec stat 的
                    // mimeType 读取（形如 "video/H264" / "video/VP8"）。只关心视频 codec。
                    val mime = str(stat, "mimeType")
                    if (mime != null && mime.startsWith("video/", ignoreCase = true) &&
                        firstVideoCodec == null
                    ) {
                        firstVideoCodec = stat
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

        // 优先按 outbound-rtp.codecId 精确关联发送编码器：同一 PC 上同时存在发送/接收
        // 两个视频 codec stat，直接取第一个可能把接收侧（如 VP8）误报成发送编码。
        val resolvedCodec = outboundCodecId
            ?.let { report.statsMap[it] }
            ?.takeIf { str(it, "mimeType")?.startsWith("video/", ignoreCase = true) == true }
            ?: firstVideoCodec
        if (resolvedCodec != null) {
            codecMimeType = str(resolvedCodec, "mimeType")
            codecHardware = bool(resolvedCodec, "hardware")
            codecPowerEfficient = bool(resolvedCodec, "powerEfficientEncoder")
        }

        // framesEncoded 是累计值：差分 ÷ 实际采样间隔得到发送帧率。计数回退（重协商/换编码器）
        // 或间隔异常时保持 null，避免把错误值喂给自适应阶梯。
        val sampledAtMs = SystemClock.elapsedRealtime()
        if (framesEncoded != null) {
            val prevFrames = prevOutboundFrames
            val prevAt = prevOutboundAtMs
            if (prevFrames != null && prevAt != null && sampledAtMs > prevAt &&
                framesEncoded >= prevFrames
            ) {
                outFps = (framesEncoded - prevFrames) * 1000.0 / (sampledAtMs - prevAt)
            }
            prevOutboundFrames = framesEncoded
            prevOutboundAtMs = sampledAtMs
        }

        // totalDecodeTime / totalEncodeTime 是累计秒数：用相邻两次采样的差值 ÷ 帧数差
        // 得到每帧耗时（ms）。只有两侧数值都有效且帧数递增时才计算，否则保持 null。
        val perFrameEncodeMs = perFrameMs(encodeMs, framesEncoded, prevEncodeSec, prevEncodeFrames)
        val perFrameDecodeMs = perFrameMs(decodeMs, framesDecoded, prevDecodeSec, prevDecodeFrames)
        prevEncodeSec = encodeMs
        prevEncodeFrames = framesEncoded
        prevDecodeSec = decodeMs
        prevDecodeFrames = framesDecoded

        val (p50, p95) = frameIntervalPercentiles()

        return StatsSnapshot(
            role = roleName(),
            rttMs = rttMs,
            jitterMs = jitterMs,
            fps = fps,
            outFps = outFps,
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
            availableOutgoingBitrate = availableOutgoingBitrate,
            targetBitrate = targetBitrate,
            qualityLimitationReason = qualityLimitationReason,
            codecMimeType = codecMimeType,
            codecHardware = codecHardware,
            codecPowerEfficient = codecPowerEfficient,
            perFrameEncodeMs = perFrameEncodeMs,
            perFrameDecodeMs = perFrameDecodeMs,
        )
    }

    /**
     * 由累计耗时/累计帧数的相邻差值求每帧毫秒数。
     * @param totalSec 本次采样的累计秒数（totalEncodeTime / totalDecodeTime）
     * @param frames 本次采样的累计帧数
     * @param prevSec 上次采样的累计秒数
     * @param prevFrames 上次采样的累计帧数
     */
    private fun perFrameMs(
        totalSec: Double?,
        frames: Long?,
        prevSec: Double?,
        prevFrames: Long?,
    ): Double? {
        if (totalSec == null || frames == null || prevSec == null || prevFrames == null) return null
        val dSec = totalSec - prevSec
        val dFrames = frames - prevFrames
        if (dSec <= 0 || dFrames <= 0) return null
        return dSec / dFrames * 1000.0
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
            append(" outFps=").append(s.outFps?.let { String.format(l, "%.1f", it) } ?: "-")
            append(" lost=").append(
                s.fractionLost?.let { String.format(l, "%.2f%%", it * 100) } ?: "-",
            )
            if (s.frameWidth != null && s.frameHeight != null) {
                append(" size=").append(s.frameWidth).append('x').append(s.frameHeight)
            }
            append(" totalDec=").append(fmtSec(s.totalDecodeSec, l))
            append(" totalEnc=").append(fmtSec(s.totalEncodeSec, l))
            append(" encFrames=").append(s.framesEncoded?.toString() ?: "-")
            append(" sentKB=").append(s.bytesSent?.let { String.format(l, "%.0f", it / 1024.0) }
                ?: "-")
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
            // 画质/瓶颈诊断字段：avail=带宽估计、limit=质量受限原因、tgt=目标码率、
            // codec=实际视频编码（含硬软标）、encMs/decMs=相邻采样的单帧编解码耗时。
            s.availableOutgoingBitrate?.let {
                append(" avail=").append(String.format(l, "%.0fk", it / 1000.0))
            }
            s.qualityLimitationReason?.let { append(" limit=").append(it) }
            s.targetBitrate?.let {
                append(" tgt=").append(String.format(l, "%.0fk", it / 1000.0))
            }
            s.codecMimeType?.let { mime ->
                append(" codec=").append(mime)
                s.codecHardware?.let { append("/hw=").append(it) }
                s.codecPowerEfficient?.let { append("/eff=").append(it) }
            }
            s.perFrameEncodeMs?.let {
                append(" encMs=").append(String.format(l, "%.1f", it))
            }
            s.perFrameDecodeMs?.let {
                append(" decMs=").append(String.format(l, "%.1f", it))
            }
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
        /** 发送侧实际编码帧率：framesEncoded 相邻采样差分 ÷ 采样间隔。 */
        val outFps: Double? = null,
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
        /** outbound-rtp.availableOutgoingBitrate：带宽估计（bps）。 */
        val availableOutgoingBitrate: Double? = null,
        /** outbound-rtp.targetBitrate：编码器目标码率（bps）。 */
        val targetBitrate: Double? = null,
        /** outbound-rtp.qualityLimitationReason：none / bandwidth / cpu / other。 */
        val qualityLimitationReason: String? = null,
        /** codec stat 的 mimeType（如 video/H264）；native so 无 codecName，只能走这里。 */
        val codecMimeType: String? = null,
        /** 该 codec 是否硬件实现。 */
        val codecHardware: Boolean? = null,
        /** 该 codec 是否省电编码器。 */
        val codecPowerEfficient: Boolean? = null,
        /** 相邻两次采样的单帧编码耗时（ms）；用于判断是否 CPU 受限。 */
        val perFrameEncodeMs: Double? = null,
        /** 相邻两次采样的单帧解码耗时（ms）。 */
        val perFrameDecodeMs: Double? = null,
    )

    private companion object {
        const val TAG = "ClanStats"
        const val MAX_INTERVAL_SAMPLES = 512
        const val ERROR_LOG_INTERVAL_MS = 10_000L
    }
}
