package com.netscope.wifimonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.netscope.wifimonitor.data.Fmt
import com.netscope.wifimonitor.data.WifiConnection

@Composable
fun ConnectionScreen(
    connection: WifiConnection,
    onRefresh: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { ConnectionHeader(connection, onRefresh) }

        if (connection.ssidMasked) {
            item { MaskedHint() }
        }

        item {
            SectionCard(title = "链路参数") {
                DetailRow(
                    "频段 / 信道",
                    if (connection.channel > 0) "${connection.band} · CH ${connection.channel}" else connection.band
                )
                Divider()
                DetailRow(
                    "信道带宽",
                    if (connection.channelWidthMhz > 0) "${connection.channelWidthMhz} MHz" else "-"
                )
                Divider()
                DetailRow("协议标准", connection.standard)
                Divider()
                DetailRow("加密方式", connection.security)
                Divider()
                DetailRow(
                    "协商速率",
                    if (connection.linkSpeedMbps > 0) "${connection.linkSpeedMbps} Mbps" else "-"
                )
                Divider()
                DetailRow(
                    "接收 / 最大发送",
                    "${if (connection.rxLinkSpeedMbps > 0) connection.rxLinkSpeedMbps else "-"} / " +
                        "${if (connection.maxTxLinkSpeedMbps > 0) connection.maxTxLinkSpeedMbps else "-"} Mbps"
                )
                Divider()
                DetailRow("中心频率", if (connection.frequencyMhz > 0) "${connection.frequencyMhz} MHz" else "-")
                Divider()
                DetailRow("BSSID", connection.bssid.ifBlank { "-" }, mono = true)
            }
        }

        item {
            SectionCard(title = "IP 配置") {
                DetailRow("IPv4", connection.ipv4.joinToString("\n").ifBlank { "-" }, mono = true)
                Divider()
                DetailRow(
                    "IPv6",
                    connection.ipv6.joinToString("\n").ifBlank { "未获取" },
                    mono = true
                )
                Divider()
                DetailRow("默认网关", connection.primaryGateway, mono = true)
                Divider()
                DetailRow(
                    "DNS",
                    connection.dnsServers.joinToString("\n").ifBlank { "-" },
                    mono = true
                )
                Divider()
                DetailRow("网络接口", connection.interfaceName, mono = true)
                Divider()
                DetailRow("计费类型", if (connection.metered) "按流量计费" else "不计费")
            }
        }

        item {
            SectionCard(title = "信号质量") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SignalBars(
                        level = connection.signalLevel,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = if (connection.connected) "${connection.rssi} dBm" else "-",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (connection.connected) Fmt.rssiLabel(connection.rssi) else "无连接",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "信号等级 ${connection.signalLevel}/4。dBm 为负值，越接近 0 越强；低于 -75 dBm 时通常会出现明显丢包。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            Text(
                text = "本机 MAC 地址自 Android 6 起对所有三方应用返回 02:00:00:00:00:00，属系统隐私限制，非权限问题。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun ConnectionHeader(connection: WifiConnection, onRefresh: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (connection.connected) "已连接" else "未连接",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = connection.title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                SignalBars(
                    level = connection.signalLevel,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = if (connection.connected) {
                    "${Fmt.rssiLabel(connection.rssi)} · ${connection.rssi} dBm · ${connection.primaryIpv4}"
                } else {
                    "请先在系统设置中连接一个 WiFi 网络"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onRefresh, contentPadding = PaddingValues(0.dp)) {
                    Text("刷新", color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
        }
    }
}

@Composable
private fun MaskedHint() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.tertiaryContainer
    ) {
        Text(
            text = "系统未返回 SSID / BSSID。请到「设置 → 应用 → 与晓之盒 → 权限」授予「位置信息」，" +
                "并确认系统定位开关已打开（Android 12+ 的隐私限制），然后点击刷新。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            modifier = Modifier.padding(14.dp)
        )
    }
}
