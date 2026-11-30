package com.fantaysea.clan.media

import com.fantaysea.clan.BuildConfig
import org.webrtc.PeerConnection

/**
 * 单个 ICE server 的纯数据描述。
 *
 * 刻意不直接依赖 [PeerConnection.IceServer]：STUN/TURN 的解析规则可以脱离 WebRTC native 库
 * 做 JVM 单测，只有真正创建 PeerConnection 时才转换。
 */
data class IceServerSpec(
    val urls: List<String>,
    val username: String = "",
    val password: String = "",
)

/**
 * WebRTC 媒体参数与 ICE 配置。
 *
 * STUN/TURN 通过 Gradle 属性注入到 BuildConfig：
 * - `CLAN_STUN_URLS`：逗号分隔的 STUN URL，默认一个公共 STUN；
 * - `CLAN_TURN_URL` / `CLAN_TURN_USERNAME` / `CLAN_TURN_PASSWORD`：TURN 地址与长期凭据，
 *   URL、用户名、密码三者齐全时才启用。
 *
 * 服务端不参与 TURN 部署，也不下发凭据。
 */
object WebRtcConfig {

    /**
     * 屏幕采集帧率。
     *
     * 实测（590x1280，局域网）：30fps 时接收端丢帧约 3%，45fps 时升到约 17.5%（编码耗时未变，
     * 瓶颈在解码/合成侧），而换来的延迟收益仅约 10ms（帧间隔 P50 34.5ms → 29.5ms）。
     * 弱解码端会因此出现卡顿感，故保持 30；若确认控制端性能富余，可单独提到 45 做 A/B。
     */
    const val CAPTURE_FPS = 30

    /** 采集长边上限；720p 级别已能看清手机 UI，同时降低编码压力。 */
    const val MAX_CAPTURE_LONG_SIDE = 1280

    /**
     * 低延迟 profile 总开关。
     *
     * 开启后：恢复 CPU 过载自适应、发送端优先保帧率（降分辨率）、收紧码率上限。
     * 出现画质异常或分辨率频繁跳变时，置为 false 即可整体回到改动前的行为，
     * 无需逐个参数回滚。
     */
    const val LOW_LATENCY_PROFILE = true

    /**
     * 画质档位；仅在 [LOW_LATENCY_PROFILE] = true 时生效。
     *
     * - 0 = 延迟优化提交（9ca498b）里的当前值，一键回退画质用；
     * - 1 = 均衡（默认推荐）：采集长边 1600、码率适度上调，配合 H.264 硬编；
     * - 2 = 清晰优先（A/B 用）：采集长边 1920、码率进一步上调。
     *
     * 任何档位都不触碰 [FIELD_TRIALS]：playout=0 的延迟优化恒定生效。
     * 模糊问题在延迟优化之前就存在，根因是采集端 1280 长边下采样与从未指定 codec，
     * 因此本档位专门针对这两个恒定根因，不回退任何延迟参数。
     */
    const val QUALITY_TIER = 1

    /**
     * 是否通过 [org.webrtc.RtpTransceiver.setCodecPreferences] 优先 H.264 High Profile。
     *
     * 默认 codec 顺序由 libwebrtc 决定（通常 VP8 优先），Android ARM 上 VP8 多为软编，
     * 同码率清晰度低于硬件 H.264 HP。置 false 可回到默认协商（可单独 A/B）。
     */
    const val PREFER_H264_HIGH_PROFILE = true

    /**
     * 屏幕共享的码率上下限；控制端只收不发，因此只在发送侧生效。
     *
     * 低延迟目标下刻意压低上限：原值 1.5M/3M 在移动端软编或弱硬编设备上会把帧堆在编码队列里，
     * 表现为“画面越来越滞后”。回退值为 START=1_500_000、MAX=3_000_000。
     *
     * 注意 [MAX_VIDEO_BITRATE_BPS] 只是码率分配器的上限，实际生效天花板是
     * [SENDER_MAX_BITRATE_BPS]（直接下发到编码器），两者不必相等。
     */
    const val MIN_VIDEO_BITRATE_BPS = 200_000
    const val START_VIDEO_BITRATE_BPS = 1_200_000
    const val MAX_VIDEO_BITRATE_BPS = 2_000_000

    /**
     * 发送端编码约束（通过 [org.webrtc.RtpSender.setParameters] 下发）。
     *
     * `maxFramerate` 与采集帧率对齐，避免编码器按更高帧率排队；`maxBitrate` 取起始码率，
     * 把编码器的硬上限压在“够看清楚 UI”的水平，超出部分交给 WebRTC 降分辨率处理。
     */
    const val SENDER_MAX_BITRATE_BPS = 1_200_000

    /** 与 [CAPTURE_FPS] 保持一致，否则编码器会把超出部分排队或丢弃。 */
    const val SENDER_MAX_FRAMERATE = CAPTURE_FPS

    // ── 画质档位派生值 ─────────────────────────────────────────
    // 原常量（MAX_CAPTURE_LONG_SIDE / START_、MAX_、SENDER_MAX_BITRATE_BPS）保留为 tier0 的
    // 文档值与兼容引用；实际生效值一律走下面的 accessor，便于单个 QUALITY_TIER 开关整体回退。

    private const val LONG_SIDE_TIER2 = 1920
    private const val LONG_SIDE_TIER1 = 1600

    /**
     * 当前采集长边。tier0 回退到历史值 1280；tier1=1600、tier2=1920。
     *
     * 长边 3120 的手机屏，1280/1600/1920 分别得到宽 590/738/886（偶数化后），
     * 像素数相对基线 +0% / +56% / +125%。只有提高采集长边才能恢复文字笔画。
     */
    val captureLongSide: Int
        get() = when {
            !LOW_LATENCY_PROFILE || QUALITY_TIER == 0 -> MAX_CAPTURE_LONG_SIDE
            QUALITY_TIER == 2 -> LONG_SIDE_TIER2
            else -> LONG_SIDE_TIER1
        }

    /** 当前起始码率；tier1/2 按像素倍率上调，避免分辨率提升后每像素比特数下降。 */
    val startBitrateBps: Int
        get() = when {
            !LOW_LATENCY_PROFILE -> 1_500_000
            QUALITY_TIER == 0 -> START_VIDEO_BITRATE_BPS
            QUALITY_TIER == 2 -> 2_400_000
            else -> 1_800_000
        }

    /** 当前码率分配器上限。 */
    val maxBitrateBps: Int
        get() = when {
            !LOW_LATENCY_PROFILE -> 3_000_000
            QUALITY_TIER == 0 -> MAX_VIDEO_BITRATE_BPS
            QUALITY_TIER == 2 -> 3_400_000
            else -> 2_600_000
        }

    /** 当前下发到编码器的硬上限；与 [startBitrateBps] 对齐。 */
    val senderMaxBitrateBps: Int
        get() = when {
            !LOW_LATENCY_PROFILE -> SENDER_MAX_BITRATE_BPS
            QUALITY_TIER == 0 -> SENDER_MAX_BITRATE_BPS
            QUALITY_TIER == 2 -> 2_400_000
            else -> 1_800_000
        }

    /**
     * 低延迟 field trials。
     *
     * 取值均已在本机 M150 二进制（`libjingle_peerconnection_so.so`）与 M150 源码
     * `video/rtp_video_stream_receiver2.cc` 中核实，不是凭记忆填写：
     *
     * - `WebRTC-ForcePlayoutDelay`：源码里以 `ParseFieldTrial` 解析 `min_ms` / `max_ms`，
     *   命中后**覆盖**每个包携带的 playout delay 限制，直接决定接收端抖动缓冲的目标延迟。
     *   屏幕共享默认会申请较大的缓冲（实测局域网已达 45–50ms，弱网会涨到数百毫秒），
     *   远程控制场景宁愿偶发卡顿也不要稳定滞后，故压到 0。
     * - 若后续在丢包网络上出现频繁冻结，把 `max_ms` 调到 40–80 作为折中即可。
     */
    const val FIELD_TRIALS = "WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:0/"

    /** PC 进入 DISCONNECTED 后等待恢复的时间，超过后结束媒体会话。 */
    const val RECONNECT_GRACE_MS = 15_000L

    /** getStats 采样周期；延迟诊断用，不宜过小以免自身成为负载。 */
    const val STATS_SAMPLE_INTERVAL_MS = 2_000L

    /** 双方通过该 DataChannel 互报自身网络指标（延迟/丢包/抖动）。 */
    const val PEER_STATS_CHANNEL_LABEL = "clan-peer-stats"

    /** 超过该时间没有收到对端指标即视为失效，UI 回落到「检测中」。 */
    const val PEER_STATS_STALE_TIMEOUT_MS = 8_000L

    /**
     * 控制端远端画面健康判定。
     *
     * 只有“已收到首帧且最近仍有新帧”才允许向被控端发送操作；超过该时间没有新帧就视为
     * 画面停滞并锁定操作，避免用户对着已经冻结的画面继续点击。
     */
    const val REMOTE_VIDEO_STALL_TIMEOUT_MS = 5_000L
    const val REMOTE_VIDEO_HEALTH_CHECK_INTERVAL_MS = 1_000L

    /**
     * 等待对端 SDP 协商的超时时间。
     *
     * 服务端 accept 后只允许 120 秒建立连接；本地必须更早收敛，否则用户会长时间
     * 停在「连接中」。控制端 30 秒收不到 answer 即失败并给出具体原因。
     * 被控端在采集就绪后才开始计时，此时控制端的 offer 通常已经在信令缓冲区里，
     * 20 秒收不到基本可判定对端未收到/未处理 offer。
     */
    const val CONTROLLER_ANSWER_TIMEOUT_MS = 30_000L
    const val CONTROLLED_OFFER_TIMEOUT_MS = 20_000L

    /**
     * 媒体准备看门狗：从进入 Preparing 起，到 PeerConnection 创建完成。
     * 覆盖「等待投屏授权 / 前台服务启动 / offer 创建」这些没有 PeerConnection 回调的阶段。
     */
    const val MEDIA_PREPARE_TIMEOUT_MS = 25_000L

    /** SDP 已互换但 P2P 迟迟不连通（ICE 黑洞）的本地兜底。 */
    const val MEDIA_CONNECT_TIMEOUT_MS = 30_000L

    /**
     * 语音通话：来电超时与音频 SDP 重协商超时。
     *
     * 振铃等待以服务端 RING_TTL(30s) 为准；这里只作信令丢失时的本地兜底，
     * 故意留 15 秒余量让 CALL_TIMEOUT / CALL_REJECT 先到达，避免误报"对方未接听"。
     */
    const val CALL_RING_TIMEOUT_MS = 45_000L
    const val CALL_AUDIO_NEGOTIATION_TIMEOUT_MS = 20_000L

    /**
     * 协商超时的绝对上限：网络断连期间 [CALL_AUDIO_NEGOTIATION_TIMEOUT_MS] 暂停计时，
     * 但总时长超过该值仍收敛，避免 UI 永久停在"正在建立语音"。
     */
    const val CALL_AUDIO_NEGOTIATION_HARD_CAP_MS = 60_000L

    /** 未进入会话前到达的信令缓存时间（与服务端 120s 连接截止对齐）与最多缓存的会话数。 */
    const val SIGNAL_TTL_MS = 120_000L
    const val SIGNAL_MAX_SESSIONS = 4

    /** 运行时构造的 ICE servers；未配置 STUN/TURN 时为空列表（局域网 host 候选仍可用）。 */
    val iceServers: List<PeerConnection.IceServer> by lazy {
        specToIceServers(
            parseIceServers(
                stunUrls = BuildConfig.CLAN_STUN_URLS,
                turnUrl = BuildConfig.CLAN_TURN_URL,
                turnUsername = BuildConfig.CLAN_TURN_USERNAME,
                turnPassword = BuildConfig.CLAN_TURN_PASSWORD,
            ),
        )
    }

    /**
     * 把 Gradle 属性字符串解析为 ICE server 列表。
     * STUN 允许逗号分隔多个地址；TURN 只接受一条，且必须同时提供用户名和密码。
     */
    fun parseIceServers(
        stunUrls: String,
        turnUrl: String,
        turnUsername: String,
        turnPassword: String,
    ): List<IceServerSpec> = buildList {
        val stuns = stunUrls.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (stuns.isNotEmpty()) add(IceServerSpec(urls = stuns))

        val turn = turnUrl.trim()
        val user = turnUsername.trim()
        if (turn.isNotEmpty() && user.isNotEmpty() && turnPassword.isNotEmpty()) {
            add(IceServerSpec(urls = listOf(turn), username = user, password = turnPassword))
        }
    }

    private fun specToIceServers(specs: List<IceServerSpec>): List<PeerConnection.IceServer> =
        specs.map { spec ->
            PeerConnection.IceServer.builder(spec.urls)
                .setUsername(spec.username)
                .setPassword(spec.password)
                .createIceServer()
        }
}
