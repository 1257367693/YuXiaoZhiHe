package com.netscope.wifimonitor.data

import android.net.TrafficStats
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 基于 TrafficStats 的秒级速率采样。
 *
 * TrafficStats 返回的是「开机以来累计字节数」，因此速率必须用相邻两次采样求差；
 * 计数器在极少数情况下会回绕，差值为负时按 0 处理。
 *
 * WiFi / 移动网络的拆分方式：总量 - 移动网络量。TrafficStats 没有直接暴露
 * 「仅 WiFi」计数器的接口，这是在无系统权限下最可靠的近似。
 */
object TrafficMonitor {

    private const val WINDOW = 60
    private const val INTERVAL_MS = 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    private val history = ArrayList<RatePoint>(WINDOW + 1)
    private var sessionRx = 0L
    private var sessionTx = 0L
    private var startedAt = 0L

    private val _snapshot = MutableStateFlow(TrafficSnapshot.Empty)
    val snapshot: StateFlow<TrafficSnapshot> = _snapshot.asStateFlow()

    @Synchronized
    fun start() {
        if (job != null) return
        startedAt = SystemClock.elapsedRealtime()
        sessionRx = 0
        sessionTx = 0
        history.clear()
        job = scope.launch { loop() }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private fun safeStat(value: Long): Long = if (value < 0) 0 else value

    private suspend fun loop() {
        var prevTotalRx = safeStat(TrafficStats.getTotalRxBytes())
        var prevTotalTx = safeStat(TrafficStats.getTotalTxBytes())
        var prevMobileRx = safeStat(TrafficStats.getMobileRxBytes())
        var prevMobileTx = safeStat(TrafficStats.getMobileTxBytes())
        var prevTime = SystemClock.elapsedRealtime()

        while (true) {
            delay(INTERVAL_MS)

            val now = SystemClock.elapsedRealtime()
            val dtSec = ((now - prevTime).coerceAtLeast(1L)) / 1000f

            val totalRx = safeStat(TrafficStats.getTotalRxBytes())
            val totalTx = safeStat(TrafficStats.getTotalTxBytes())
            val mobileRx = safeStat(TrafficStats.getMobileRxBytes())
            val mobileTx = safeStat(TrafficStats.getMobileTxBytes())

            val dTotalRx = (totalRx - prevTotalRx).coerceAtLeast(0L)
            val dTotalTx = (totalTx - prevTotalTx).coerceAtLeast(0L)
            val dMobileRx = (mobileRx - prevMobileRx).coerceAtLeast(0L)
            val dMobileTx = (mobileTx - prevMobileTx).coerceAtLeast(0L)

            val dWifiRx = (dTotalRx - dMobileRx).coerceAtLeast(0L)
            val dWifiTx = (dTotalTx - dMobileTx).coerceAtLeast(0L)

            val rxBps = (dWifiRx / dtSec).toLong()
            val txBps = (dWifiTx / dtSec).toLong()

            sessionRx += dWifiRx
            sessionTx += dWifiTx

            val t = (now - startedAt) / 1000L
            history.add(RatePoint(t, rxBps.toFloat(), txBps.toFloat()))
            while (history.size > WINDOW) history.removeAt(0)

            _snapshot.value = TrafficSnapshot(
                rxBps = rxBps,
                txBps = txBps,
                sessionRxBytes = sessionRx,
                sessionTxBytes = sessionTx,
                wifiRxTotal = (totalRx - mobileRx).coerceAtLeast(0L),
                wifiTxTotal = (totalTx - mobileTx).coerceAtLeast(0L),
                mobileRxTotal = mobileRx,
                mobileTxTotal = mobileTx,
                history = history.toList(),
                runningSec = t
            )

            prevTotalRx = totalRx
            prevTotalTx = totalTx
            prevMobileRx = mobileRx
            prevMobileTx = mobileTx
            prevTime = now
        }
    }
}
