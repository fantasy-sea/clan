package com.fantaysea.clan.media

/**
 * SESSION_CONNECTED 上报重试节奏。
 *
 * 服务端只有在收到该帧后才把会话推进到 CONNECTED；一次丢失就会让控制端停在
 * 「连接中…」。这里给出确定性的重试预算：首次立即发送，之后按 2/5/10/20/30/50 秒
 * 退避，总计 117 秒，小于服务端 CONNECT_TTL（120 秒），保证在服务端判超时前
 * 始终有补报机会，同时发送次数有硬上限（7 次）。
 */
internal object ConnectReportBackoff {
    private val DELAYS_MS = longArrayOf(0L, 2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 50_000L)

    /** 返回第 [attempt] 次上报前的等待时长；越界表示预算用尽。 */
    fun delayFor(attempt: Int): Long? = DELAYS_MS.getOrNull(attempt)

    /** 全部重试预算；单测用于断言小于服务端连接超时。 */
    val totalMs: Long get() = DELAYS_MS.sum()

    /** 服务端 SessionService.CONNECT_TTL 的镜像值，仅供单测断言。 */
    const val SERVER_CONNECT_TTL_MS = 120_000L
}
