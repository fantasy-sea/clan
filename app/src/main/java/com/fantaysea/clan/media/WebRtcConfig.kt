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
     * 远程操作的第一优先级是「跟手」：帧率不足时，延迟再低也会感到明显卡顿。
     * 真实网络实测本机上行约 6.75Mbps、单流无丢包上限约 6Mbps，因此 60fps 必须配合
     * [SENDER_MAX_BITRATE_BPS] 硬顶与 [CAPTURE_LONG_SIDE_LADDER] 自适应降档：
     * 带宽不足时优先牺牲清晰度，而不是帧率。
     *
     * 模拟器软编跑不满 60fps，只用于功能验证；帧率验收以真机为准。
     */
    const val CAPTURE_FPS = 60

    /**
     * 采集长边阶梯（从小到大），运行时由 [CaptureQualityGovernor] 在其上移动。
     *
     * 默认 1280；持续受限时依次降到 1080 / 900 / 720 / 600，长时间稳定后才允许回升到
     * 1440 / 1600。每一档都保持屏幕原始宽高比，只改变长边，避免裁切或黑边。
     */
    val CAPTURE_LONG_SIDE_LADDER = intArrayOf(600, 720, 900, 1080, 1280, 1440, 1600)

    /** 默认采集长边；也是每个会话自适应阶梯的起点。 */
    const val DEFAULT_CAPTURE_LONG_SIDE = 1280

    /**
     * 软件编码（模拟器/无硬编设备）的固定采集参数。
     *
     * 软编跑不动 60fps，继续追求 60 只会让编码器排队、再由 CPU 过载检测压回低帧率；
     * 因此这类设备直接固定 30fps，把长边提到 1600 换清晰度，同时停用自适应阶梯，
     * 避免出现「画质一路降到 600、帧率却没升」。
     */
    const val SOFTWARE_ENCODE_LONG_SIDE = 1600
    const val SOFTWARE_ENCODE_FPS = 30

    /** [DEFAULT_CAPTURE_LONG_SIDE] 在 [CAPTURE_LONG_SIDE_LADDER] 中的下标。 */
    val DEFAULT_CAPTURE_LONG_SIDE_INDEX: Int =
        CAPTURE_LONG_SIDE_LADDER.indexOf(DEFAULT_CAPTURE_LONG_SIDE)

    // ── 自适应阶梯的判定阈值（含义见 [CaptureQualityGovernor]） ──────────

    /** 低于该发送帧率的采样视为掉帧；必须同时命中 cpu/bandwidth 受限才计入降档。 */
    const val QUALITY_DOWN_FPS = 48.0

    /** 连续命中降档条件的采样次数。 */
    const val QUALITY_DOWN_STREAK = 2

    /** 发送侧排队超过该值（ms）视为编码/发送积压，连续两次即降档。 */
    const val QUALITY_DOWN_SEND_QUEUE_MS = 30.0

    /** 连续稳定达到该时长（ms）才允许回升一档。 */
    const val QUALITY_UP_STABLE_MS = 60_000L

    /** 回升要求的最低发送帧率。 */
    const val QUALITY_UP_FPS = 54.0

    /** 回升要求的发送队列上限（ms）。 */
    const val QUALITY_UP_SEND_QUEUE_MS = 10.0

    /** 两次回升之间的最短间隔（ms），避免阶梯来回抖动。 */
    const val QUALITY_UP_COOLDOWN_MS = 10_000L

    /** 每会话最多回升的档数；防止长时间运行后反复上探 1440/1600。 */
    const val QUALITY_MAX_UP_STEPS = 2

    /** 已降到最低档仍受限时的兜底目标帧率。 */
    const val QUALITY_FALLBACK_FPS = 30

    /**
     * 低延迟 profile 总开关。
     *
     * 开启后：恢复 CPU 过载自适应，并给视频发送端下发 MAINTAIN_FRAMERATE 与码率/帧率上限。
     * 出现画质异常或分辨率频繁跳变时，置为 false 可关闭这两项；采集帧率、码率常量与
     * 自适应阶梯仍按当前配置生效。
     */
    const val LOW_LATENCY_PROFILE = true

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
     * 实测（本机公网 → 121.41.87.116:50000）：本机上行约 6.75Mbps，单流无丢包上限约 6Mbps；
     * 8/10/12Mbps 会断崖跌到 ~4.9Mbps 且丢包 38%~59%。因此：
     * - 起始 2.5Mbps 留足余量，建连瞬间不会因码率过冲触发丢包；
     * - [MAX_VIDEO_BITRATE_BPS] 与 [SENDER_MAX_BITRATE_BPS] 硬顶 5Mbps，低于 6Mbps 拐点。
     *
     * 60fps 下带宽不足时由 [CaptureQualityGovernor] 降分辨率让路，码率不再上调。
     */
    const val MIN_VIDEO_BITRATE_BPS = 400_000
    const val START_VIDEO_BITRATE_BPS = 2_500_000
    const val MAX_VIDEO_BITRATE_BPS = 5_000_000

    /**
     * 发送端编码约束（通过 [org.webrtc.RtpSender.setParameters] 下发）。
     *
     * `maxFramerate` 与采集帧率对齐，避免编码器按更高帧率排队；`maxBitrate` 是该链路
     * 无论如何都不允许突破的硬顶，超出部分交给 WebRTC 降分辨率处理。
     */
    const val SENDER_MAX_BITRATE_BPS = 5_000_000

    /** 与 [CAPTURE_FPS] 保持一致，否则编码器会把超出部分排队或丢弃。 */
    const val SENDER_MAX_FRAMERATE = CAPTURE_FPS

    /**
     * 低延迟 field trials。
     *
     * 取值均已在本机 M150 二进制（`libjingle_peerconnection_so.so`）与 M150 源码
     * `video/rtp_video_stream_receiver2.cc` 中核实，不是凭记忆填写：
     *
     * - `WebRTC-ForcePlayoutDelay`：源码里以 `ParseFieldTrial` 解析 `min_ms` / `max_ms`，
     *   命中后**覆盖**每个包携带的 playout delay 限制，直接决定接收端抖动缓冲的目标延迟。
     *   屏幕共享默认会申请较大的缓冲（实测局域网已达 45–50ms，弱网会涨到数百毫秒），
     *   远程控制场景宁愿偶发卡顿也不要稳定滞后，故下限压到 0。
     *   上限保留 60ms：真实丢包网络上 0/0 会频繁冻结，60ms 足够吸收重排又不至于明显滞后。
     */
    const val FIELD_TRIALS = "WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:60/"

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
