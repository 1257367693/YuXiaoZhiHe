package com.netscope.wifimonitor.data

import androidx.compose.runtime.Immutable

/**
 * 当前 WiFi 连接快照。
 * 所有字段都做了默认值兜底，未连接时可直接使用 [WifiConnection] 的默认实例。
 */
@Immutable
data class WifiConnection(
    val connected: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val rssi: Int = 0,
    /** 0..4 */
    val signalLevel: Int = 0,
    val frequencyMhz: Int = 0,
    val band: String = "-",
    val channel: Int = 0,
    /** 0 表示系统未上报 */
    val channelWidthMhz: Int = 0,
    val linkSpeedMbps: Int = 0,
    val rxLinkSpeedMbps: Int = 0,
    val maxTxLinkSpeedMbps: Int = 0,
    val standard: String = "-",
    val security: String = "-",
    val ipv4: List<String> = emptyList(),
    val ipv6: List<String> = emptyList(),
    val gateways: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val interfaceName: String = "-",
    val metered: Boolean = false,
    /** SSID 被系统脱敏（未授予定位权限或定位开关关闭） */
    val ssidMasked: Boolean = false,
    val updatedAt: Long = 0L
) {
    val primaryIpv4: String get() = ipv4.firstOrNull() ?: "-"
    val primaryGateway: String get() = gateways.firstOrNull() ?: "-"
    val title: String get() = if (ssidMasked || ssid.isBlank()) "未知网络" else ssid
}

/** 一次速率采样点，t 为相对监控启动的秒数 */
@Immutable
data class RatePoint(
    val t: Long,
    val rxBps: Float,
    val txBps: Float
)

@Immutable
data class TrafficSnapshot(
    val rxBps: Long = 0,
    val txBps: Long = 0,
    val sessionRxBytes: Long = 0,
    val sessionTxBytes: Long = 0,
    /** 开机以来 WiFi 累计 */
    val wifiRxTotal: Long = 0,
    val wifiTxTotal: Long = 0,
    /** 开机以来移动网络累计 */
    val mobileRxTotal: Long = 0,
    val mobileTxTotal: Long = 0,
    val history: List<RatePoint> = emptyList(),
    val runningSec: Long = 0
) {
    companion object {
        val Empty: TrafficSnapshot = TrafficSnapshot()
    }
}

enum class DeviceKind(val label: String) {
    Gateway("路由器"),
    Phone("手机/平板"),
    Computer("电脑"),
    Tv("电视/盒子"),
    Printer("打印机"),
    Speaker("智能音箱"),
    Camera("摄像头"),
    IoT("智能设备"),
    Unknown("未知设备")
}

@Immutable
data class LanDevice(
    val ip: String,
    val hostName: String? = null,
    val model: String? = null,
    val manufacturer: String? = null,
    val kind: DeviceKind = DeviceKind.Unknown,
    val openPorts: List<Int> = emptyList(),
    val mac: String? = null,
    val latencyMs: Long = -1,
    val sources: List<String> = emptyList(),
    val extra: String? = null
) {
    /** 展示用标题：型号 > 名称 > 厂商 > 设备类型 */
    val title: String
        get() = model?.takeIf { it.isNotBlank() }
            ?: hostName?.takeIf { it.isNotBlank() }
            ?: manufacturer?.takeIf { it.isNotBlank() }
            ?: kind.label

    val subtitle: String
        get() = buildList {
            manufacturer?.takeIf { it.isNotBlank() }?.let { if (it != title) add(it) }
            if (openPorts.isNotEmpty()) add("端口 ${openPorts.joinToString(",")}")
        }.joinToString(" · ")
}

sealed interface DeviceScanState {
    object Idle : DeviceScanState
    data class Scanning(val stage: String, val progress: Float) : DeviceScanState
    data class Done(
        val devices: List<LanDevice>,
        val elapsedMs: Long,
        val notes: List<String>
    ) : DeviceScanState

    data class Failed(val message: String) : DeviceScanState
}

data class ScanReport(
    val devices: List<LanDevice>,
    val elapsedMs: Long,
    val notes: List<String>
)
