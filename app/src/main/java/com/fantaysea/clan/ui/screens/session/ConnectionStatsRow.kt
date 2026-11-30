package com.fantaysea.clan.ui.screens.session

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.fantaysea.clan.media.PeerNetworkStats
import com.fantaysea.clan.media.WebRtcStatsProbe
import com.fantaysea.clan.ui.theme.ClanTheme

/**
 * 会话页的单行网络指标：帧率（仅控制端）/ 本机延迟与质量 / 对方延迟与质量。
 *
 * [onDarkChrome] 对应控制端恒为深色的顶部状态条；其余场景使用当前主题配色。
 */
@Composable
internal fun ConnectionStatsRow(
    self: WebRtcStatsProbe.StatsSnapshot,
    peer: PeerNetworkStats?,
    showFps: Boolean,
    onDarkChrome: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = if (onDarkChrome) DarkStatsPalette else themedStatsPalette()

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showFps) {
            StatsLabel(text = "帧率", palette = palette)
            Spacer(modifier = Modifier.width(4.dp))
            StatsValue(text = formatFps(self.fps), color = palette.value)
            StatsSeparator(palette)
        }
        StatsLabel(text = "本机", palette = palette)
        Spacer(modifier = Modifier.width(4.dp))
        StatsValue(text = formatLatencyMs(self.rttMs), color = palette.value)
        Spacer(modifier = Modifier.width(4.dp))
        StatsQuality(quality = networkQualityOf(self), palette = palette)
        StatsSeparator(palette)
        StatsLabel(text = "对方", palette = palette)
        Spacer(modifier = Modifier.width(4.dp))
        if (peer == null) {
            StatsQuality(quality = NetworkQuality.UNKNOWN, palette = palette)
        } else {
            StatsValue(text = formatLatencyMs(peer.rttMs), color = palette.value)
            Spacer(modifier = Modifier.width(4.dp))
            StatsQuality(quality = networkQualityOf(peer), palette = palette)
        }
    }
}

@Composable
private fun StatsLabel(text: String, palette: StatsPalette) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = palette.label,
        maxLines = 1,
    )
}

@Composable
private fun StatsValue(text: String, color: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun StatsQuality(quality: NetworkQuality, palette: StatsPalette) {
    Text(
        text = qualityLabel(quality),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = palette.quality(quality),
        maxLines = 1,
    )
}

@Composable
private fun StatsSeparator(palette: StatsPalette) {
    Text(
        text = "·",
        style = MaterialTheme.typography.labelSmall,
        color = palette.label.copy(alpha = 0.6f),
        modifier = Modifier.padding(horizontal = 6.dp),
        maxLines = 1,
    )
}

private data class StatsPalette(
    val label: Color,
    val value: Color,
    val unknown: Color,
    val good: Color,
    val fair: Color,
    val poor: Color,
) {
    fun quality(quality: NetworkQuality): Color = when (quality) {
        NetworkQuality.UNKNOWN -> unknown
        NetworkQuality.GOOD -> good
        NetworkQuality.FAIR -> fair
        NetworkQuality.POOR -> poor
    }
}

private val DarkStatsPalette = StatsPalette(
    label = Color(0xFF8A8A8A),
    value = Color(0xFFE0E0E0),
    unknown = Color(0xFF9E9E9E),
    good = Color(0xFF81C784),
    fair = Color(0xFFFFB74D),
    poor = Color(0xFFFF6B6B),
)

@Composable
private fun themedStatsPalette(): StatsPalette {
    val dark = isSystemInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    return StatsPalette(
        label = scheme.onSurfaceVariant.copy(alpha = 0.75f),
        value = scheme.onSurface,
        unknown = scheme.onSurfaceVariant,
        good = if (dark) Color(0xFF81C784) else Color(0xFF2E7D32),
        fair = if (dark) Color(0xFFFFB74D) else Color(0xFFE65100),
        poor = if (dark) Color(0xFFFF6B6B) else Color(0xFFC62828),
    )
}

@Preview(name = "控制端指标（帧率 + 本机 + 对方）", showBackground = true, backgroundColor = 0xFF141414)
@Composable
private fun ConnectionStatsDarkPreview() {
    ConnectionStatsRow(
        self = WebRtcStatsProbe.StatsSnapshot(
            fps = 30.0,
            rttMs = 42.0,
            jitterMs = 6.0,
            fractionLost = 0.0,
        ),
        peer = PeerNetworkStats(rttMs = 65.0, jitterMs = 12.0, lossFraction = 0.02),
        showFps = true,
        onDarkChrome = true,
        modifier = Modifier.padding(16.dp),
    )
}

@Preview(name = "被控端指标（无帧率 · 对方检测中）", showBackground = true)
@Composable
private fun ConnectionStatsThemedPreview() {
    ClanTheme {
        ConnectionStatsRow(
            self = WebRtcStatsProbe.StatsSnapshot(rttMs = 42.0, jitterMs = 6.0, fractionLost = 0.0),
            peer = null,
            showFps = false,
            onDarkChrome = false,
            modifier = Modifier.padding(16.dp),
        )
    }
}
