package com.netscope.wifimonitor

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netscope.wifimonitor.data.DeviceScanState
import com.netscope.wifimonitor.data.DeviceScanner
import com.netscope.wifimonitor.data.TrafficMonitor
import com.netscope.wifimonitor.data.TrafficSnapshot
import com.netscope.wifimonitor.data.WifiConnection
import com.netscope.wifimonitor.data.WifiRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class NetScopeViewModel(app: Application) : AndroidViewModel(app) {

    private val wifiRepository = WifiRepository(app)
    private val scanner = DeviceScanner(app)

    val connection: StateFlow<WifiConnection> = wifiRepository.observe()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = WifiConnection()
        )

    val traffic: StateFlow<TrafficSnapshot> = TrafficMonitor.snapshot

    private val _scanState = MutableStateFlow<DeviceScanState>(DeviceScanState.Idle)
    val scanState: StateFlow<DeviceScanState> = _scanState.asStateFlow()

    init {
        // 服务未启动时（例如被系统回收）也能保证采样运行
        TrafficMonitor.start()
    }

    fun refreshConnection() {
        wifiRepository.refresh()
    }

    fun startScan() {
        if (_scanState.value is DeviceScanState.Scanning) return
        viewModelScope.launch {
            _scanState.value = DeviceScanState.Scanning("准备扫描…", 0.01f)
            try {
                val report = scanner.scan { stage, progress ->
                    _scanState.value = DeviceScanState.Scanning(stage, progress)
                }
                _scanState.value = DeviceScanState.Done(
                    devices = report.devices,
                    elapsedMs = report.elapsedMs,
                    notes = report.notes
                )
            } catch (e: Exception) {
                _scanState.value = DeviceScanState.Failed(e.message ?: "扫描过程出现异常")
            }
        }
    }
}
