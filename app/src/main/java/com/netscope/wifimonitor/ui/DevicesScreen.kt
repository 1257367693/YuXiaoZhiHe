package com.netscope.wifimonitor.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.netscope.wifimonitor.data.DeviceKind
import com.netscope.wifimonitor.data.DeviceScanState
import com.netscope.wifimonitor.data.LanDevice

@Composable
fun DevicesScreen(
    state: DeviceScanState,
    localIp: String,
    onScan: () -> Unit,
    onManage: (LanDevice) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "本机 IP  $localIp",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = when (state) {
                        is DeviceScanState.Done -> "发现 ${state.devices.size} 台设备 · 用时 ${state.elapsedMs / 1000} 秒"
                        is DeviceScanState.Scanning -> state.stage
                        else -> "扫描本网段全部地址"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(
                onClick = onScan,
                enabled = state !is DeviceScanState.Scanning
            ) {
                Text(if (state is DeviceScanState.Scanning) "扫描中" else "开始扫描")
            }
        }

        Divider()

        when (state) {
            is DeviceScanState.Scanning -> {
                val animatedProgress by animateFloatAsState(
                    targetValue = state.progress.coerceIn(0f, 1f),
                    animationSpec = tween(durationMillis = 260),
                    label = "scanProgress"
                )
                Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
                    LinearProgressIndicator(
                        progress = animatedProgress,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PulsingDot(MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = state.stage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is DeviceScanState.Done -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(state.devices, key = { it.ip }) { device ->
                        DeviceCard(device, onManage)
                    }
                    item { NotesBlock(state.notes) }
                }
            }

            is DeviceScanState.Failed -> {
                CenteredHint(state.message)
            }

            else -> {
                CenteredHint("点击「开始扫描」，用 ICMP + SSDP + mDNS 探测当前 WiFi 下的在线设备")
            }
        }
    }
}

@Composable
private fun DeviceCard(device: LanDevice, onManage: (LanDevice) -> Unit) {
    // 5555 是 ADB 默认端口；命中即认为对方开启了网络调试，可尝试文件管理
    val adbCapable = device.openPorts.contains(5555)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (adbCapable) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = device.ip,
                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.width(8.dp))
                Tag(device.kind.label, kindColor(device.kind))
                Spacer(Modifier.weight(1f))
                if (device.latencyMs >= 0) {
                    Text(
                        text = "${device.latencyMs} ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = device.title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (device.subtitle.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = device.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (device.sources.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "探测来源 " + device.sources.joinToString(" / "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (adbCapable) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tag("ADB 调试已开启", MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { onManage(device) }) {
                        Text("文件管理", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun NotesBlock(notes: List<String>) {
    Column(modifier = Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        notes.forEach { note ->
            Text(
                text = "· $note",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CenteredHint(text: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun kindColor(kind: DeviceKind): Color = when (kind) {
    DeviceKind.Gateway -> MaterialTheme.colorScheme.primary
    DeviceKind.Tv -> MaterialTheme.colorScheme.tertiary
    DeviceKind.Printer -> MaterialTheme.colorScheme.secondary
    DeviceKind.Computer -> MaterialTheme.colorScheme.secondary
    DeviceKind.Phone -> MaterialTheme.colorScheme.primary
    DeviceKind.Speaker -> MaterialTheme.colorScheme.tertiary
    DeviceKind.Camera -> MaterialTheme.colorScheme.error
    DeviceKind.IoT -> MaterialTheme.colorScheme.tertiary
    DeviceKind.Unknown -> MaterialTheme.colorScheme.onSurfaceVariant
}
