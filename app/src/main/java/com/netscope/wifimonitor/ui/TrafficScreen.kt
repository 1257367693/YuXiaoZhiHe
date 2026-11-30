package com.netscope.wifimonitor.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netscope.wifimonitor.ToolViewModel
import com.netscope.wifimonitor.data.Fmt
import com.netscope.wifimonitor.data.NetTools
import com.netscope.wifimonitor.data.RatePoint
import com.netscope.wifimonitor.data.SpeedPhase
import com.netscope.wifimonitor.data.TrafficSnapshot

@Composable
fun TrafficScreen(
    snapshot: TrafficSnapshot,
    toolViewModel: ToolViewModel
) {
    val rxColor = MaterialTheme.colorScheme.primary
    val txColor = MaterialTheme.colorScheme.tertiary

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "rateHeader") {
            RateHeader(snapshot.rxBps, snapshot.txBps, rxColor, txColor)
        }
        item(key = "rateChart") {
            RateChartCard(snapshot, rxColor, txColor)
        }
        item(key = "speedTest") {
            SpeedTestCard(toolViewModel)
        }
        item(key = "ping") {
            PingCard(toolViewModel)
        }
        item(key = "usage") {
            UsageCard(snapshot)
        }
        item(key = "note") {
            Text(
                text = "速率由 TrafficStats 累计计数器的相邻采样差值得到（1 秒一次）。" +
                    "WiFi 用量 = 总用量 − 移动数据用量，是系统未开放「仅 WiFi 计数器」时最接近的估算方式。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
            )
        }
    }
}

// ---------------------------------------------------------------------- 速率

@Composable
private fun RateHeader(rxBps: Long, txBps: Long, rxColor: Color, txColor: Color) {
    // 数值做平滑过渡，避免每秒采样带来的跳变；只驱动一个文本节点，代价可控
    val rx by animateFloatAsState(
        targetValue = rxBps.toFloat(),
        animationSpec = tween(durationMillis = 500),
        label = "rxRate"
    )
    val tx by animateFloatAsState(
        targetValue = txBps.toFloat(),
        animationSpec = tween(durationMillis = 500),
        label = "txRate"
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 22.dp, horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "下载",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = Fmt.rate(rx.toLong()),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(44.dp)
                    .background(MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.16f))
            )
            Column(modifier = Modifier.weight(1f).padding(start = 20.dp)) {
                Text(
                    text = "上传",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = Fmt.rate(tx.toLong()),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

@Composable
private fun RateChartCard(snapshot: TrafficSnapshot, rxColor: Color, txColor: Color) {
    val peak = remember(snapshot.history) {
        snapshot.history.maxOfOrNull { maxOf(it.rxBps, it.txBps) }?.toLong() ?: 0L
    }

    SectionCard(title = "最近 60 秒速率曲线") {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            LegendDot(rxColor, "下载")
            LegendDot(txColor, "上传")
            Spacer(Modifier.weight(1f))
            Text(
                text = "峰值 " + Fmt.rate(peak),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(12.dp))
        RateChart(snapshot.history, rxColor, txColor)
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RateChart(history: List<RatePoint>, rxColor: Color, txColor: Color) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(150.dp)
    ) {
        for (k in 1..3) {
            val y = size.height * k / 4f
            drawLine(
                color = gridColor,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1f
            )
        }

        if (history.size < 2) return@Canvas

        val peak = history.maxOf { maxOf(it.rxBps, it.txBps) }.coerceAtLeast(1024f)
        val count = history.size
        val usableHeight = size.height * 0.92f

        fun xOf(index: Int): Float = size.width * index / (count - 1).toFloat()
        fun yOf(value: Float): Float =
            size.height - (value / peak).coerceIn(0f, 1f) * usableHeight

        val rxPath = Path()
        val txPath = Path()
        history.forEachIndexed { index, point ->
            val x = xOf(index)
            if (index == 0) {
                rxPath.moveTo(x, yOf(point.rxBps))
                txPath.moveTo(x, yOf(point.txBps))
            } else {
                rxPath.lineTo(x, yOf(point.rxBps))
                txPath.lineTo(x, yOf(point.txBps))
            }
        }

        drawPath(rxPath, rxColor, style = Stroke(2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(txPath, txColor, style = Stroke(2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

// ---------------------------------------------------------------------- 测速

@Composable
private fun SpeedTestCard(viewModel: ToolViewModel) {
    val state by viewModel.speedState.collectAsStateWithLifecycle()
    var presetIndex by rememberSaveable { mutableIntStateOf(0) }
    val preset = NetTools.PRESETS[presetIndex.coerceIn(0, NetTools.PRESETS.lastIndex)]

    val animatedDownload by animateFloatAsState(
        targetValue = state.downloadMbps.toFloat(),
        animationSpec = tween(400),
        label = "downloadMbps"
    )
    val animatedUpload by animateFloatAsState(
        targetValue = state.uploadMbps.toFloat(),
        animationSpec = tween(400),
        label = "uploadMbps"
    )
    val animatedProgress by animateFloatAsState(
        targetValue = state.progress,
        animationSpec = tween(320),
        label = "speedProgress"
    )

    SectionCard(title = "网络测速") {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NetTools.PRESETS.forEachIndexed { index, item ->
                FilterChip(
                    selected = presetIndex == index,
                    onClick = { if (!state.running) presetIndex = index },
                    enabled = !state.running,
                    label = { Text(item.name, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        Row(modifier = Modifier.fillMaxWidth()) {
            MetricColumn(
                label = "下载",
                value = Fmt.mbps(animatedDownload.toDouble()),
                unit = "Mbps",
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            MetricColumn(
                label = "上传",
                value = if (preset.supportsUpload || state.uploadMbps > 0) {
                    Fmt.mbps(animatedUpload.toDouble())
                } else {
                    "—"
                },
                unit = "Mbps",
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.weight(1f)
            )
            MetricColumn(
                label = "延迟",
                value = if (state.latencyMs > 0) {
                    String.format(java.util.Locale.US, "%.0f", state.latencyMs)
                } else {
                    "—"
                },
                unit = "ms",
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(14.dp))
        ProgressTrack(
            progress = animatedProgress,
            active = state.running,
            color = MaterialTheme.colorScheme.primary
        )

        Spacer(Modifier.height(12.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.running) {
                PulsingDot(MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = state.message ?: state.idleMessage ?: if (state.running) "测试中…" else "点击右侧按钮开始测速",
                style = MaterialTheme.typography.bodySmall,
                color = if (state.phase == SpeedPhase.Failed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(12.dp))
            FilledTonalButton(
                onClick = {
                    if (state.running) viewModel.cancelSpeedTest()
                    else viewModel.runSpeedTest(preset)
                }
            ) {
                Text(if (state.running) "停止" else "开始")
            }
        }

        if (state.phase == SpeedPhase.Done) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = "本次取样 下载 ${Fmt.bytes(state.downloadedBytes)}" +
                    if (state.uploadedBytes > 0) " · 上传 ${Fmt.bytes(state.uploadedBytes)}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun MetricColumn(
    label: String,
    value: String,
    unit: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                color = color
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = unit,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 3.dp)
            )
        }
    }
}

@Composable
private fun ProgressTrack(progress: Float, active: Boolean, color: Color) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(trackColor)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(CircleShape)
                .background(if (active || progress > 0f) color else Color.Transparent)
        )
    }
}

// ---------------------------------------------------------------------- ping

@Composable
private fun PingCard(viewModel: ToolViewModel) {
    val state by viewModel.pingState.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    var host by rememberSaveable { mutableStateOf("www.baidu.com") }

    SectionCard(title = "Ping 测试") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("域名或 IP") },
                placeholder = { Text("例如 www.baidu.com") },
                shape = MaterialTheme.shapes.medium,
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        keyboard?.hide()
                        viewModel.runPing(host)
                    }
                )
            )
            Spacer(Modifier.width(10.dp))
            FilledTonalButton(
                onClick = {
                    keyboard?.hide()
                    viewModel.runPing(host)
                },
                enabled = !state.running
            ) {
                Text(if (state.running) "测试中" else "测试")
            }
        }

        AnimatedVisibility(
            visible = state.report != null || state.error != null,
            enter = fadeIn(tween(200)) + expandVertically(tween(240)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(200))
        ) {
            Column {
                Spacer(Modifier.height(14.dp))

                val report = state.report
                if (report != null && report.samples.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = Fmt.ms(report.avgMs),
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "平均时延",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                        Spacer(Modifier.weight(1f))
                        Tag(report.method, MaterialTheme.colorScheme.secondary)
                    }

                    Spacer(Modifier.height(10.dp))
                    PingSparkline(report.samples, MaterialTheme.colorScheme.primary)

                    Spacer(Modifier.height(8.dp))
                    Divider()
                    DetailRow("最小 / 最大", "${Fmt.ms(report.minMs)} / ${Fmt.ms(report.maxMs)}")
                    DetailRow("抖动", Fmt.ms(report.jitterMs))
                    DetailRow(
                        "丢包",
                        if (report.sent > 0) "${report.lossPercent}%（${report.received}/${report.sent}）" else "-"
                    )
                    report.resolvedIp?.let { DetailRow("解析 IP", it, mono = true) }
                }

                state.error?.let { message ->
                    if (state.report?.samples.isNullOrEmpty()) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        if (state.report == null && state.error == null) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = "支持任意域名或 IP。ping 走系统 ICMP，目标禁 ping 时自动退回 TCP 握手探测。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 每个探测包的时延柱状图，一眼看出抖动与突发。 */
@Composable
private fun PingSparkline(samples: List<Double>, color: Color) {
    val max = remember(samples) { samples.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0 }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
    ) {
        if (samples.isEmpty()) return@Canvas
        val slot = size.width / samples.size
        val barWidth = (slot * 0.5f).coerceAtMost(18f)
        samples.forEachIndexed { index, ms ->
            val ratio = (ms / max).toFloat().coerceIn(0.05f, 1f)
            val barHeight = size.height * ratio
            drawRoundRect(
                color = color.copy(alpha = 0.35f + 0.65f * ratio),
                topLeft = Offset(index * slot + (slot - barWidth) / 2f, size.height - barHeight),
                size = androidx.compose.ui.geometry.Size(barWidth, barHeight),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(barWidth / 2f)
            )
        }
    }
}

// ---------------------------------------------------------------------- 用量

@Composable
private fun UsageCard(snapshot: TrafficSnapshot) {
    SectionCard(title = "累计用量") {
        DetailRow("本次会话 下载", Fmt.bytes(snapshot.sessionRxBytes))
        Divider()
        DetailRow("本次会话 上传", Fmt.bytes(snapshot.sessionTxBytes))
        Divider()
        DetailRow("开机以来 WiFi 下载", Fmt.bytes(snapshot.wifiRxTotal))
        Divider()
        DetailRow("开机以来 WiFi 上传", Fmt.bytes(snapshot.wifiTxTotal))
        Divider()
        DetailRow(
            "开机以来 移动数据",
            "${Fmt.bytes(snapshot.mobileRxTotal)} / ${Fmt.bytes(snapshot.mobileTxTotal)}"
        )
        Divider()
        DetailRow("采样时长", Fmt.duration(snapshot.runningSec))
    }
}
