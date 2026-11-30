package com.netscope.wifimonitor.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address

/**
 * 采集当前 WiFi 连接、链路参数与 IP 配置。
 *
 * 说明：
 * - SSID/BSSID 在 Android 12+ 需要 ACCESS_FINE_LOCATION 且系统定位开关打开，否则会被脱敏。
 * - 本机 MAC 自 Android 6 起对所有三方应用返回 02:00:00:00:00:00，属系统限制。
 */
class WifiRepository(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager: ConnectivityManager? =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val wifiManager: WifiManager? =
        appContext.getSystemService(WifiManager::class.java)

    private val refreshSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    /** 请求一次立即重读（例如手动刷新、扫描结果更新后） */
    fun refresh() {
        refreshSignal.tryEmit(Unit)
    }

    fun observe(): Flow<WifiConnection> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                trySend(read(network, networkCapabilities))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                trySend(read(network, null))
            }

            override fun onLost(network: Network) {
                trySend(WifiConnection())
            }
        }

        try {
            connectivityManager?.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
            // 忽略：部分定制系统在极端状态下会抛异常
        }

        trySend(read(connectivityManager?.activeNetwork, null))

        // 首次读取可能发生在进程尚未被判定为前台的瞬间（Android 12+ 此时按后台处理，
        // SSID/BSSID 会被脱敏）。补读一次，避免界面一直停留在「未知网络」。
        val settleJob = launch {
            delay(1_200)
            trySend(read(connectivityManager?.activeNetwork, null))
        }

        val refreshJob = launch {
            refreshSignal.collect {
                trySend(read(connectivityManager?.activeNetwork, null))
            }
        }

        awaitClose {
            settleJob.cancel()
            refreshJob.cancel()
            runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
        }
    }

    private fun read(network: Network?, capsIn: NetworkCapabilities?): WifiConnection {
        val cm = connectivityManager ?: return WifiConnection()
        val n = network ?: cm.activeNetwork ?: return WifiConnection()
        val caps = capsIn ?: cm.getNetworkCapabilities(n) ?: return WifiConnection()
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return WifiConnection()

        val lp = cm.getLinkProperties(n)
        val info = wifiInfo(caps) ?: return WifiConnection()

        val ssidRaw = info.ssid.orEmpty()
        val ssid = ssidRaw.trim('"')
        val ssidMasked = isSsidMasked(ssidRaw)

        val bssid = info.bssid.orEmpty()
        val rssi = info.rssi
        val frequency = info.frequency
        val scan = findScanResult(bssid)

        Log.d(
            TAG,
            "read: rawSsid=$ssidRaw ssid=$ssid masked=$ssidMasked bssid=$bssid " +
                "rssi=$rssi freq=$frequency scanHit=${scan != null} " +
                "caps=${scan?.capabilities}"
        )

        // getLinkSpeedMbps() 是 @SystemApi，三方应用不可用；
        // getLinkSpeed() 虽被标记废弃，但仍是唯一可读的「当前协商速率」。
        @Suppress("DEPRECATION")
        val linkSpeed = info.linkSpeed
        val rxSpeed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.rxLinkSpeedMbps else 0
        val maxTxSpeed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            info.maxSupportedTxLinkSpeedMbps
        } else {
            0
        }
        val standard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            standardLabel(info.wifiStandard)
        } else {
            "系统未上报（需 Android 11+）"
        }

        val ipv4 = ArrayList<String>(2)
        val ipv6 = ArrayList<String>(2)
        lp?.linkAddresses?.forEach { la ->
            val host = la.address?.hostAddress ?: return@forEach
            val clean = host.substringBefore('%')
            if (la.address is Inet4Address) ipv4.add(clean) else ipv6.add(clean)
        }

        val gateways = lp?.routes
            ?.filter { it.isDefaultRoute }
            ?.mapNotNull { it.gateway?.hostAddress?.substringBefore('%') }
            ?.distinct()
            .orEmpty()

        val dns = lp?.dnsServers
            ?.mapNotNull { it.hostAddress?.substringBefore('%') }
            ?.distinct()
            .orEmpty()

        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

        return WifiConnection(
            connected = true,
            ssid = ssid,
            bssid = bssid,
            rssi = rssi,
            signalLevel = WifiManager.calculateSignalLevel(rssi, 5),
            frequencyMhz = frequency,
            band = bandOf(frequency),
            channel = channelOf(frequency),
            channelWidthMhz = channelWidthOf(scan),
            linkSpeedMbps = linkSpeed,
            rxLinkSpeedMbps = rxSpeed,
            maxTxLinkSpeedMbps = maxTxSpeed,
            standard = standard,
            security = securityOf(scan?.capabilities),
            ipv4 = ipv4,
            ipv6 = ipv6,
            gateways = gateways,
            dnsServers = dns,
            interfaceName = lp?.interfaceName ?: "-",
            metered = metered,
            ssidMasked = ssidMasked,
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun wifiInfo(caps: NetworkCapabilities?): WifiInfo? {
        val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            caps?.transportInfo as? WifiInfo
        } else {
            null
        }
        @Suppress("DEPRECATION")
        val fromManager = runCatching { wifiManager?.connectionInfo }.getOrNull()

        // 部分 ROM 上 NetworkCapabilities 携带的 WifiInfo 会被脱敏，而
        // WifiManager.connectionInfo 仍是真实值，此时取后者。
        return when {
            fromCaps == null -> fromManager
            fromManager == null -> fromCaps
            isSsidMasked(fromCaps.ssid) && !isSsidMasked(fromManager.ssid) -> fromManager
            else -> fromCaps
        }
    }

    /**
     * 扫描结果仅用于补充「信道带宽」和「加密方式」这两项 WifiInfo 不提供的字段。
     * 未授予定位/附近设备权限时会静默失败，此时对应字段显示为「-」。
     */
    private fun findScanResult(bssid: String): ScanResult? {
        if (bssid.isBlank()) return null
        return try {
            wifiManager?.scanResults?.firstOrNull { it.BSSID.equals(bssid, ignoreCase = true) }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private companion object {

        const val TAG = "NetScopeWifi"

        fun isSsidMasked(raw: String?): Boolean {
            val s = raw?.trim()?.trim('"') ?: return true
            return s.isEmpty() || s.equals("<unknown ssid>", ignoreCase = true)
        }

        fun bandOf(freqMhz: Int): String = when {
            freqMhz in 2400..2500 -> "2.4 GHz"
            freqMhz in 4900..5895 -> "5 GHz"
            freqMhz in 5925..7125 -> "6 GHz"
            freqMhz > 0 -> "未知频段"
            else -> "-"
        }

        fun channelOf(freqMhz: Int): Int = when {
            freqMhz == 2484 -> 14
            freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
            freqMhz in 5000..5895 -> (freqMhz - 5000) / 5
            freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
            else -> 0
        }

        fun channelWidthOf(scan: ScanResult?): Int {
            val w = scan?.channelWidth ?: return 0
            return when (w) {
                0 -> 20
                1 -> 40
                2 -> 80
                3 -> 160
                4 -> 80
                5 -> 320
                else -> 0
            }
        }

        fun securityOf(capabilities: String?): String {
            val cap = capabilities ?: return "未知（需定位权限）"
            return when {
                cap.contains("EAP") -> "WPA2/WPA3-Enterprise"
                cap.contains("SAE") && cap.contains("PSK") -> "WPA2/WPA3 混合"
                cap.contains("SAE") -> "WPA3-SAE"
                cap.contains("OWE") -> "OWE（开放加密）"
                cap.contains("RSN") -> "WPA2-PSK"
                cap.contains("WPA") -> "WPA-PSK"
                cap.contains("WEP") -> "WEP"
                else -> "开放网络"
            }
        }

        fun standardLabel(standard: Int): String = when (standard) {
            1 -> "802.11 legacy"
            4 -> "WiFi 4 (802.11n)"
            5 -> "WiFi 5 (802.11ac)"
            6 -> "WiFi 6 (802.11ax)"
            7 -> "802.11ad (60GHz)"
            8 -> "WiFi 7 (802.11be)"
            else -> "未知"
        }
    }
}
