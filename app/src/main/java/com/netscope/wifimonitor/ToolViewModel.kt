package com.netscope.wifimonitor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.netscope.wifimonitor.data.NetTools
import com.netscope.wifimonitor.data.PingReport
import com.netscope.wifimonitor.data.SpeedPhase
import com.netscope.wifimonitor.data.SpeedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** ping 面板的可观察状态。 */
data class PingUiState(
    val running: Boolean = false,
    val host: String = "",
    val report: PingReport? = null,
    val error: String? = null
)

/**
 * 网络工具（测速 / ping）的状态持有者。
 *
 * 与 [NetScopeViewModel] 分开，避免每秒一次的流量采样把工具卡片一起重组。
 */
class ToolViewModel : ViewModel() {

    private val _pingState = MutableStateFlow(PingUiState())
    val pingState: StateFlow<PingUiState> = _pingState.asStateFlow()

    private val _speedState = MutableStateFlow(SpeedState())
    val speedState: StateFlow<SpeedState> = _speedState.asStateFlow()

    private var pingJob: Job? = null
    private var speedJob: Job? = null

    fun runPing(host: String) {
        val target = NetTools.normalizeHost(host)
        if (target.isEmpty()) {
            _pingState.value = PingUiState(host = host, error = "请输入域名或 IP")
            return
        }
        pingJob?.cancel()
        pingJob = viewModelScope.launch {
            _pingState.value = PingUiState(running = true, host = target)
            val report = runCatching { NetTools.ping(target, count = 5) }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    null
                }
            _pingState.value = when {
                report == null -> PingUiState(host = target, error = "测试中断")
                else -> PingUiState(host = target, report = report, error = report.error)
            }
        }
    }

    fun runSpeedTest(preset: NetTools.SpeedPreset) {
        if (_speedState.value.running) return
        speedJob?.cancel()
        speedJob = viewModelScope.launch {
            _speedState.value = SpeedState(phase = SpeedPhase.Latency, message = "正在测量时延…")

            val latency = withTimeoutOrNull(12_000) { NetTools.measureLatency(preset.downloadUrl) } ?: 0.0
            _speedState.update {
                it.copy(
                    phase = SpeedPhase.Download,
                    latencyMs = latency,
                    progress = 0.05f,
                    message = "正在测试下载…"
                )
            }

            val downloadBytes = runCatching {
                NetTools.measureDownload(preset.downloadUrl, durationMs = DOWNLOAD_MS) { mbps, bytes, p ->
                    _speedState.update {
                        it.copy(
                            downloadMbps = mbps,
                            downloadedBytes = bytes,
                            progress = 0.05f + p * 0.7f
                        )
                    }
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                _speedState.value = SpeedState(
                    phase = SpeedPhase.Failed,
                    message = "下载测试失败：${NetTools.errorText(error)}"
                )
                return@launch
            }

            val uploadUrl = preset.uploadUrl
            if (uploadUrl.isNullOrBlank()) {
                _speedState.update {
                    it.copy(
                        phase = SpeedPhase.Done,
                        progress = 1f,
                        downloadedBytes = downloadBytes,
                        uploadedBytes = 0L,
                        message = "该节点不提供上传测试 · " +
                            verdict(_speedState.value.downloadMbps, _speedState.value.latencyMs)
                    )
                }
                return@launch
            }

            _speedState.update {
                it.copy(phase = SpeedPhase.Upload, progress = 0.75f, message = "正在测试上传…")
            }

            val uploadBytes = runCatching {
                NetTools.measureUpload(uploadUrl, durationMs = UPLOAD_MS) { mbps, bytes, p ->
                    _speedState.update {
                        it.copy(
                            uploadMbps = mbps,
                            uploadedBytes = bytes,
                            progress = 0.75f + p * 0.25f
                        )
                    }
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                // 上传失败不影响已测得的下载结果
                _speedState.update {
                    it.copy(
                        phase = SpeedPhase.Done,
                        progress = 1f,
                        downloadedBytes = downloadBytes,
                        message = "上传测试失败：${NetTools.errorText(error)}"
                    )
                }
                return@launch
            }

            _speedState.update {
                it.copy(
                    phase = SpeedPhase.Done,
                    progress = 1f,
                    downloadedBytes = downloadBytes,
                    uploadedBytes = uploadBytes,
                    message = verdict(it.downloadMbps, it.latencyMs)
                )
            }
        }
    }

    fun cancelSpeedTest() {
        speedJob?.cancel()
        speedJob = null
        _speedState.value = SpeedState(phase = SpeedPhase.Idle, idleMessage = "已取消测速")
    }

    /** 根据实测吞吐给出结论，避免只给数字不给判断。 */
    private fun verdict(downloadMbps: Double, latencyMs: Double): String = when {
        downloadMbps <= 0.0 -> "未取得有效下载速率"
        downloadMbps >= 200 -> "带宽充足，可流畅观看 4K，局域网传大文件也很快"
        downloadMbps >= 80 -> "带宽良好，支持 4K 流媒体与高速下载"
        downloadMbps >= 30 -> "可流畅播放 1080P，日常下载体验良好"
        downloadMbps >= 8 && latencyMs > 150 -> "带宽够用但时延偏高，建议换 5GHz 频段或靠近路由器"
        downloadMbps >= 8 -> "满足高清视频与日常浏览，大文件下载偏慢"
        else -> "带宽偏低，可能信号弱、距离远，或被运营商限速"
    }

    private companion object {
        const val DOWNLOAD_MS = 8_000L
        const val UPLOAD_MS = 8_000L
    }
}
