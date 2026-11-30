package com.netscope.wifimonitor.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 一次 ping 的结果。 */
data class PingReport(
    val host: String,
    val resolvedIp: String? = null,
    val sent: Int = 0,
    val received: Int = 0,
    val minMs: Double = 0.0,
    val avgMs: Double = 0.0,
    val maxMs: Double = 0.0,
    /** 相邻样本差值的平均值，反映链路抖动 */
    val jitterMs: Double = 0.0,
    val samples: List<Double> = emptyList(),
    /** 说明是 ICMP 还是 TCP 兜底探测 */
    val method: String = "ICMP",
    val error: String? = null
) {
    val lossPercent: Int
        get() = if (sent <= 0) 0 else (((sent - received) * 100.0) / sent).roundToInt()
}

enum class SpeedPhase { Idle, Latency, Download, Upload, Done, Failed }

/** 测速的实时状态，供 UI 直接渲染。 */
data class SpeedState(
    val phase: SpeedPhase = SpeedPhase.Idle,
    val downloadMbps: Double = 0.0,
    val uploadMbps: Double = 0.0,
    val latencyMs: Double = 0.0,
    val downloadedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val progress: Float = 0f,
    val message: String? = null,
    val idleMessage: String? = null
) {
    val running: Boolean
        get() = phase == SpeedPhase.Latency || phase == SpeedPhase.Download || phase == SpeedPhase.Upload
}

/**
 * 网络诊断工具：ICMP ping 与 HTTP 吞吐测速。
 *
 * ping 走系统自带的 `/system/bin/ping`，拿到的是真实 ICMP 往返时延；
 * 无该二进制或被策略拦截时退回 TCP 握手时延探测（会标注为 TCP）。
 * 测速用 HTTP 流式读写，按时长窗口统计平均吞吐，避免小文件被 TCP 慢启动污染。
 */
object NetTools {

    /**
     * 常用测速节点。
     *
     * 下载靠「时长窗口」截断，因此用大文件地址最稳（镜像站的大 ISO 比专用测速文件更持久）。
     * 上传只有 Cloudflare 提供公开接收端，其余节点只测下载。
     */
    val PRESETS = listOf(
        SpeedPreset(
            name = "清华镜像",
            downloadUrl = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-releases/22.04/ubuntu-22.04.5-live-server-amd64.iso"
        ),
        SpeedPreset(
            name = "阿里云",
            downloadUrl = "https://mirrors.aliyun.com/ubuntu-releases/22.04/ubuntu-22.04.5-live-server-amd64.iso"
        ),
        SpeedPreset(
            name = "Cloudflare",
            downloadUrl = "https://speed.cloudflare.com/__down?bytes=1073741824",
            uploadUrl = "https://speed.cloudflare.com/__up"
        )
    )

    /** 测速节点：仅有下载地址时跳过上传阶段 */
    data class SpeedPreset(
        val name: String,
        val downloadUrl: String,
        val uploadUrl: String? = null
    ) {
        val supportsUpload: Boolean get() = !uploadUrl.isNullOrBlank()
    }

    private val TIME_RE = Regex("time[=<]\\s*([0-9]+(?:\\.[0-9]+)?)\\s*ms")
    private val LOSS_RE = Regex("([0-9]+)%\\s*packet loss")
    private val FROM_RE = Regex("from\\s+([0-9a-fA-F:.]+)")

    // ------------------------------------------------------------------ Ping

    suspend fun ping(rawHost: String, count: Int = 5): PingReport = withContext(Dispatchers.IO) {
        val host = normalizeHost(rawHost)
        if (host.isEmpty()) return@withContext PingReport(rawHost, error = "请输入要测试的域名或 IP")

        val resolved = runCatching { InetAddress.getByName(host).hostAddress }.getOrNull()

        val viaIcmp = runCatching { icmpPing(host, count) }.getOrNull()
        if (viaIcmp != null && viaIcmp.samples.isNotEmpty()) {
            return@withContext buildReport(host, resolved, viaIcmp, "ICMP")
        }

        // ICMP 不可用（无权限 / 无 ping 二进制 / 目标禁 ping）时退回 TCP 握手
        val viaTcp = runCatching { tcpPing(resolved ?: host, count) }.getOrNull()
        if (viaTcp != null && viaTcp.samples.isNotEmpty()) {
            return@withContext buildReport(host, resolved, viaTcp, "TCP 443")
        }

        PingReport(
            host = host,
            resolvedIp = resolved,
            sent = count,
            error = "无法连通 $host：目标可能屏蔽了 ICMP，且 TCP 443 也没有响应"
        )
    }

    private data class RawPing(val sent: Int, val received: Int, val samples: List<Double>)

    private fun icmpPing(host: String, count: Int): RawPing {
        val process = ProcessBuilder(
            "/system/bin/ping", "-c", count.toString(), "-W", "2", "-i", "0.3", host
        ).redirectErrorStream(true).start()

        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor(count * 2L + 5L, TimeUnit.SECONDS)

        val samples = TIME_RE.findAll(output)
            .mapNotNull { it.groupValues.getOrNull(1)?.toDoubleOrNull() }
            .toList()

        val sent = count
        val received = samples.size
        val lossReported = LOSS_RE.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val effectiveReceived = if (received == 0 && lossReported == 100) 0 else received

        return RawPing(sent, effectiveReceived, samples)
    }

    private fun tcpPing(host: String, count: Int): RawPing {
        val samples = mutableListOf<Double>()
        repeat(count) {
            val startNs = System.nanoTime()
            val ok = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, 443), 1_500)
                }
            }.isSuccess
            if (ok) samples.add((System.nanoTime() - startNs) / 1_000_000.0)
            runCatching { Thread.sleep(120) }
        }
        return RawPing(count, samples.size, samples)
    }

    private fun buildReport(
        host: String,
        resolvedIp: String?,
        raw: RawPing,
        method: String
    ): PingReport {
        val samples = raw.samples
        if (samples.isEmpty()) {
            return PingReport(
                host = host,
                resolvedIp = resolvedIp,
                sent = raw.sent,
                method = method,
                error = "$host 全部丢包"
            )
        }
        val avg = samples.average()
        val jitter = if (samples.size < 2) 0.0 else {
            var sum = 0.0
            for (i in 1 until samples.size) sum += abs(samples[i] - samples[i - 1])
            sum / (samples.size - 1)
        }
        val variance = samples.sumOf { (it - avg) * (it - avg) } / samples.size
        return PingReport(
            host = host,
            resolvedIp = resolvedIp,
            sent = raw.sent,
            received = samples.size,
            minMs = samples.min(),
            avgMs = avg,
            maxMs = samples.max(),
            jitterMs = if (jitter > 0) jitter else sqrt(variance),
            samples = samples,
            method = method
        )
    }

    // ------------------------------------------------------------------ 测速

    /**
     * 下载吞吐测试。
     *
     * 在固定时长窗口内持续读取，统计平均吞吐；窗口足够长才能跳过 TCP 慢启动阶段，
     * 因此默认取 8 秒而不是「下载固定 10MB」。
     */
    suspend fun measureDownload(
        url: String,
        durationMs: Long = 8_000,
        onSample: (mbps: Double, bytes: Long, progress: Float) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val connection = open(url)
        try {
            val input = BufferedInputStream(connection.inputStream, BUFFER_SIZE)
            val buffer = ByteArray(BUFFER_SIZE)
            val startNs = System.nanoTime()
            val deadline = startNs + durationMs * 1_000_000
            var total = 0L
            var lastReport = startNs

            while (System.nanoTime() < deadline) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                val now = System.nanoTime()
                if (now - lastReport >= SAMPLE_INTERVAL_NS) {
                    onSample(mbpsOf(total, now - startNs), total, progressOf(startNs, now, durationMs))
                    lastReport = now
                }
            }
            val elapsed = System.nanoTime() - startNs
            if (elapsed > 0) onSample(mbpsOf(total, elapsed), total, 1f)
            total
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** 上传吞吐测试：以分块流式写入，达到时长窗口即停止，不等待服务端响应体。 */
    suspend fun measureUpload(
        url: String,
        durationMs: Long = 8_000,
        onSample: (mbps: Double, bytes: Long, progress: Float) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val connection = open(url).apply {
            requestMethod = "POST"
            doOutput = true
            setChunkedStreamingMode(CHUNK_SIZE)
        }

        val chunk = ByteArray(CHUNK_SIZE).also { java.util.Random().nextBytes(it) }
        var total = 0L
        try {
            val output = connection.outputStream
            val startNs = System.nanoTime()
            val deadline = startNs + durationMs * 1_000_000
            var lastReport = startNs

            while (System.nanoTime() < deadline) {
                output.write(chunk)
                total += chunk.size
                val now = System.nanoTime()
                if (now - lastReport >= SAMPLE_INTERVAL_NS) {
                    output.flush()
                    onSample(mbpsOf(total, now - startNs), total, progressOf(startNs, now, durationMs))
                    lastReport = now
                }
            }
            runCatching { output.flush() }
            val elapsed = System.nanoTime() - startNs
            if (elapsed > 0) onSample(mbpsOf(total, elapsed), total, 1f)
            // 主动中断请求：服务端可能仍在读，这里不等响应，避免拖长测试时间
            runCatching { output.close() }
        } catch (_: Exception) {
            // 中途截断属于预期行为
        } finally {
            runCatching { connection.disconnect() }
        }
        total
    }

    /** 先测一次到测速节点的握手时延，作为结果里的「延迟」。 */
    suspend fun measureLatency(url: String): Double = withContext(Dispatchers.IO) {
        val parsed = runCatching { URL(url) }.getOrNull() ?: return@withContext 0.0
        val host = parsed.host ?: return@withContext 0.0
        val port = parsed.port.takeIf { it > 0 } ?: 443

        var best = 0.0
        // 连测 3 次取最小值，排除首次 DNS 解析与握手抖动的干扰
        repeat(3) {
            val startNs = System.nanoTime()
            val ok = runCatching {
                Socket().use { it.connect(InetSocketAddress(host, port), 3_000) }
            }.isSuccess
            if (ok) {
                val ms = (System.nanoTime() - startNs) / 1_000_000.0
                if (best == 0.0 || ms < best) best = ms
            }
        }
        best
    }

    private fun open(url: String): HttpURLConnection {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", "NetScope/2.0 (Android)")
            // 关闭压缩，避免统计到的是解压前/后的不同字节数
            setRequestProperty("Accept-Encoding", "identity")
        }
        connection.connect()

        // 提前判状态码：404/403 时 HttpURLConnection 会抛 FileNotFoundException，
        // 其 message 是整条 URL，直接抛给用户看毫无意义
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            runCatching { connection.disconnect() }
            throw IOException("HTTP $code")
        }
        return connection
    }

    /** 把底层异常翻译成用户能采取行动的一句话。 */
    fun errorText(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            error is java.io.FileNotFoundException || message.startsWith("HTTP 404") ->
                "测速文件已不存在（404），换个节点试试"

            message.startsWith("HTTP 403") -> "节点拒绝访问（403），换个节点试试"
            message.startsWith("HTTP ") -> "节点返回异常状态：$message"
            error is java.net.UnknownHostException -> "域名解析失败，请检查网络或换节点"
            error is java.net.SocketTimeoutException -> "连接节点超时，可能被限速或屏蔽"
            error is java.net.ConnectException -> "无法连接节点，网络可能受限"
            error is javax.net.ssl.SSLException -> "TLS 握手失败，节点可能被干扰"
            message.isBlank() -> "测试中断，请重试"
            else -> message.take(48)
        }
    }

    private fun mbpsOf(bytes: Long, elapsedNs: Long): Double =
        if (elapsedNs <= 0) 0.0 else bytes * 8.0 / (elapsedNs / 1_000_000_000.0) / 1_000_000.0

    private fun progressOf(startNs: Long, nowNs: Long, durationMs: Long): Float =
        (((nowNs - startNs) / 1_000_000.0) / durationMs).toFloat().coerceIn(0f, 1f)

    fun normalizeHost(input: String): String = input.trim()
        .removePrefix("http://")
        .removePrefix("https://")
        .substringBefore('/')
        .substringBefore(':')
        .trim()

    private const val BUFFER_SIZE = 128 * 1024
    private const val CHUNK_SIZE = 256 * 1024
    private const val SAMPLE_INTERVAL_NS = 200_000_000L
}
