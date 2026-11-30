package com.netscope.wifimonitor.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Xml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * 局域网设备发现。
 *
 * Android 没有读取路由器客户端列表的 API，因此这里采用三条互补路径：
 * 1. ICMP 扫描  —— 发现存活 IP
 * 2. SSDP/UPnP  —— 从设备描述 XML 拿到 manufacturer / modelName（型号识别率最高的来源）
 * 3. mDNS       —— 从 TXT 记录拿到 md / model / fn 等字段
 * 最后用端口指纹推断设备类型。识别不到型号时如实标注为「未知设备」。
 */
class DeviceScanner(private val context: Context) {

    private data class Subnet(val hosts: List<String>, val gateway: String?)

    private data class SsdpEntry(
        val ip: String,
        val location: String?,
        val server: String?,
        val st: String?
    )

    private data class UpnpDevice(
        val friendlyName: String?,
        val model: String?,
        val manufacturer: String?,
        val kind: DeviceKind
    )

    private data class MdnsEntry(
        val ip: String,
        val name: String?,
        val model: String?,
        val manufacturer: String?,
        val kind: DeviceKind
    )

    private data class HttpFingerprint(
        val server: String?,
        val title: String?,
        val model: String?,
        val vendor: String?,
        val kind: DeviceKind
    )

    private data class HttpRule(
        val keys: List<String>,
        val vendor: String,
        val kind: DeviceKind = DeviceKind.Unknown
    )

    private class MutableDevice(val ip: String) {
        var hostName: String? = null
        var model: String? = null
        var manufacturer: String? = null
        var latencyMs: Long = -1
        var kind: DeviceKind = DeviceKind.Unknown
        var extra: String? = null
        val openPorts: MutableList<Int> = mutableListOf()
        val sources: MutableSet<String> = mutableSetOf()
    }

    suspend fun scan(onProgress: (String, Float) -> Unit): ScanReport = coroutineScope {
        val startAt = SystemClock.elapsedRealtime()
        val notes = mutableListOf<String>()

        onProgress("解析本机网段…", 0.02f)
        val subnet = detectSubnet()
        if (subnet == null) {
            return@coroutineScope ScanReport(
                devices = emptyList(),
                elapsedMs = SystemClock.elapsedRealtime() - startAt,
                notes = listOf("未获取到 IPv4 地址，请确认已连接 WiFi 且网络可用")
            )
        }

        val hosts = subnet.hosts
        val total = hosts.size.coerceAtLeast(1)

        val pingJob = async(Dispatchers.IO) {
            pingSweep(hosts) { done ->
                onProgress(
                    "ICMP 探测 $done/$total",
                    0.08f + 0.42f * (done.toFloat() / total)
                )
            }
        }
        val ssdpJob = async(Dispatchers.IO) { ssdpDiscover(notes) }
        val mdnsJob = async(Dispatchers.IO) { mdnsDiscover() }

        onProgress("SSDP / mDNS 发现中…", 0.15f)

        val pinged = pingJob.await()
        val ssdp = ssdpJob.await()
        val mdns = mdnsJob.await()

        onProgress("合并设备信息…", 0.55f)

        val merged = LinkedHashMap<String, MutableDevice>()
        fun deviceOf(ip: String): MutableDevice = merged.getOrPut(ip) { MutableDevice(ip) }

        pinged.forEach { (ip, ms) ->
            deviceOf(ip).apply {
                latencyMs = ms
                sources.add("ICMP")
            }
        }

        if (ssdp.isNotEmpty()) {
            val descriptions = ssdp.map { entry ->
                async(Dispatchers.IO) { entry to entry.location?.let { fetchDescription(it) } }
            }.awaitAll()

            descriptions.forEach { (entry, desc) ->
                val d = deviceOf(entry.ip)
                d.sources.add("SSDP")
                if (desc != null) {
                    if (d.hostName == null) d.hostName = desc.friendlyName
                    if (d.model == null) d.model = desc.model
                    if (d.manufacturer == null) d.manufacturer = desc.manufacturer
                    if (d.kind == DeviceKind.Unknown) d.kind = desc.kind
                }
                if (d.extra == null && entry.server != null) d.extra = entry.server
            }
        }

        mdns.forEach { entry ->
            val d = deviceOf(entry.ip)
            d.sources.add("mDNS")
            if (d.hostName == null) d.hostName = entry.name
            if (d.model == null) d.model = entry.model
            if (d.manufacturer == null) d.manufacturer = entry.manufacturer
            if (d.kind == DeviceKind.Unknown) d.kind = entry.kind
        }

        subnet.gateway?.let { gw ->
            deviceOf(gw).apply {
                sources.add("网关")
                if (kind == DeviceKind.Unknown) kind = DeviceKind.Gateway
            }
        }

        onProgress("探测服务端口…", 0.75f)
        val targets = merged.keys.toList()
        val sem = Semaphore(24)
        val portResults = targets.map { ip ->
            async(Dispatchers.IO) { sem.withPermit { ip to probePorts(ip) } }
        }.awaitAll()
        portResults.forEach { (ip, ports) -> merged[ip]?.openPorts?.addAll(ports) }

        // HTTP 指纹：读取 Server 响应头与页面 <title>，
        // 这是识别路由器、NAS、摄像头、打印机厂商与型号最有效的补充手段。
        onProgress("识别设备指纹…", 0.85f)
        val fpSem = Semaphore(10)
        val fpTargets = merged.values.filter { d -> d.openPorts.any { it in HTTP_PORTS } }
        val fingerprints = fpTargets.map { d ->
            async(Dispatchers.IO) {
                fpSem.withPermit { d.ip to httpFingerprint(d.ip, d.openPorts) }
            }
        }.awaitAll()

        fingerprints.forEach { (ip, fp) ->
            if (fp == null) return@forEach
            val d = merged[ip] ?: return@forEach
            d.sources.add("HTTP")
            if (d.model == null) d.model = fp.model
            if (d.manufacturer == null) d.manufacturer = fp.vendor
            if (d.kind == DeviceKind.Unknown) d.kind = fp.kind
            if (d.extra == null) d.extra = fp.server
            if (d.hostName == null) d.hostName = fp.title
        }

        onProgress("整理结果…", 0.95f)

        val gateway = subnet.gateway
        val devices = merged.values.map { d ->
            LanDevice(
                ip = d.ip,
                hostName = d.hostName,
                model = d.model,
                manufacturer = d.manufacturer,
                kind = resolveKind(d, gateway),
                openPorts = d.openPorts.distinct().sorted(),
                mac = null,
                latencyMs = d.latencyMs,
                sources = d.sources.toList(),
                extra = d.extra
            )
        }.sortedWith(
            compareBy<LanDevice>({ if (it.ip == gateway) 0 else 1 }, { ipToLong(it.ip) })
        )

        if (devices.size <= 1) {
            notes.add("仅发现少量设备：路由器可能开启了 AP 隔离，或设备处于休眠/随机化 MAC 状态。")
        }
        notes.add("安卓不开放 AP 客户端列表，本结果来自主动探测，静默设备可能遗漏。")

        ScanReport(
            devices = devices,
            elapsedMs = SystemClock.elapsedRealtime() - startAt,
            notes = notes.toList()
        )
    }

    // ---------------------------------------------------------------- 网段

    private fun detectSubnet(): Subnet? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = cm.activeNetwork ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
        val addr = la.address as Inet4Address
        val bytes = addr.address
        if (bytes.size != 4) return null

        val ipInt = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

        // 网段大于 /24 时只扫本机所在 /24，避免 6 万多个地址的扫描耗时
        val prefix = la.prefixLength.coerceIn(24, 30)
        val mask = -1 shl (32 - prefix)
        val networkInt = ipInt and mask
        val broadcast = networkInt or mask.inv()

        val hosts = ArrayList<String>(256)
        var i = networkInt + 1
        while (i < broadcast) {
            if (i != ipInt) hosts.add(intToIp(i))
            i++
        }

        val gateway = lp.routes.firstOrNull { it.isDefaultRoute }
            ?.gateway?.hostAddress?.substringBefore('%')

        return Subnet(hosts, gateway)
    }

    private fun intToIp(v: Int): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    private fun ipToLong(ip: String): Long {
        val parts = ip.split('.')
        if (parts.size != 4) return Long.MAX_VALUE
        var r = 0L
        parts.forEach { p -> r = (r shl 8) or (p.toLongOrNull() ?: 0L) }
        return r
    }

    // ---------------------------------------------------------------- ICMP

    private suspend fun pingSweep(
        hosts: List<String>,
        onStep: (Int) -> Unit
    ): Map<String, Long> = coroutineScope {
        val sem = Semaphore(48)
        val mutex = Mutex()
        var done = 0
        hosts.map { ip ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val ms = pingOnce(ip)
                    mutex.withLock {
                        done++
                        if (done % 8 == 0) onStep(done)
                    }
                    if (ms != null) ip to ms else null
                }
            }
        }.awaitAll().filterNotNull().toMap()
    }

    private fun pingOnce(ip: String): Long? {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val process = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", ip)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(1500, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroy()
                null
            } else {
                runCatching { process.inputStream.close() }
                if (process.exitValue() == 0) SystemClock.elapsedRealtime() - t0 else null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- 端口

    private fun probePorts(ip: String): List<Int> =
        PROBE_PORTS.filter { port -> connectTest(ip, port) }

    private fun connectTest(ip: String, port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, port), 250)
            true
        }
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------ HTTP 指纹

    /**
     * 向设备的明文 HTTP 端口取一次首页，用响应头与 <title> 做指纹匹配。
     * 很多设备的默认首页标题直接就是型号（如 TL-WDR7660、DS220+），
     * 因此这是不依赖 UPnP 也能拿到型号的一条现实路径。
     */
    private fun httpFingerprint(ip: String, ports: List<Int>): HttpFingerprint? {
        val port = ports.firstOrNull { it in HTTP_PORTS } ?: return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$ip:$port/").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1200
                readTimeout = 1500
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) NetScope/1.0")
            }
            val code = conn.responseCode
            val server = conn.getHeaderField("Server")?.takeIf { it.isNotBlank() }

            val body = if (code in 200..399) {
                val buf = ByteArray(16_384)
                val n = runCatching { conn.inputStream.use { it.read(buf) } }.getOrDefault(0)
                if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
            } else {
                ""
            }

            val title = cleanTitle(
                TITLE_REGEX.find(body)
                    ?.groupValues?.getOrNull(1)
                    ?.replace(TAG_REGEX, " ")
                    ?.let(::unescapeHtml)
            )

            if (server == null && title == null && body.isEmpty()) return null

            val haystack = buildString {
                append(server.orEmpty().lowercase())
                append(' ')
                append(title.orEmpty().lowercase())
                append(' ')
                append(body.take(4_000).lowercase())
            }

            var vendor: String? = null
            var kind = DeviceKind.Unknown
            for (rule in HTTP_RULES) {
                if (rule.keys.any { haystack.contains(it) }) {
                    if (vendor == null) vendor = rule.vendor
                    if (kind == DeviceKind.Unknown) kind = rule.kind
                }
            }

            HttpFingerprint(
                server = server,
                title = title,
                model = modelFromTitle(title),
                vendor = vendor,
                kind = kind
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 清洗页面标题：折叠空白、剔除「正在跳转 / Loading」这类跳转页与错误页，
     * 再去掉「- 登录」这种不携带信息的后缀。
     */
    private fun cleanTitle(raw: String?): String? {
        var t = raw?.replace(WHITESPACE_REGEX, " ")?.trim() ?: return null
        if (t.isEmpty() || t.length > 60) return null
        val low = t.lowercase()
        if (JUMP_WORDS.any { low.contains(it) }) return null
        t = t.replace(TITLE_SUFFIX_REGEX, "").trim()
        return t.takeIf { it.length >= 2 }
    }

    /** 标题里像型号的片段才当作型号，避免把「登录」「路由器管理」这类文案当型号。 */
    private fun modelFromTitle(title: String?): String? {        val t = title?.trim() ?: return null
        if (t.lowercase() in GENERIC_TITLES) return null
        if (t.length < 3 || t.length > 40) return null
        return if (MODEL_REGEX.containsMatchIn(t)) t else null
    }

    private fun unescapeHtml(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    private fun resolveKind(d: MutableDevice, gateway: String?): DeviceKind {
        if (d.kind != DeviceKind.Unknown) return d.kind
        val ports = d.openPorts.toSet()
        return when {
            d.ip == gateway -> DeviceKind.Gateway
            ports.contains(9100) || ports.contains(515) || ports.contains(631) -> DeviceKind.Printer
            ports.contains(8008) || ports.contains(8009) -> DeviceKind.Tv
            ports.contains(62078) -> DeviceKind.Phone
            ports.contains(445) || ports.contains(139) -> DeviceKind.Computer
            ports.contains(7547) -> DeviceKind.Gateway
            else -> DeviceKind.Unknown
        }
    }

    // ---------------------------------------------------------------- SSDP

    private fun ssdpDiscover(notes: MutableList<String>): List<SsdpEntry> {
        val wifiManager = context.getSystemService(WifiManager::class.java)
        val lock = wifiManager?.createMulticastLock("netscope-ssdp")
        runCatching {
            lock?.setReferenceCounted(true)
            lock?.acquire()
        }

        var socketRef: DatagramSocket? = null
        try {
            val sock = DatagramSocket()
            socketRef = sock
            val payload = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: ssdp:all\r\n\r\n"
                ).toByteArray()
            val group = InetAddress.getByName("239.255.255.250")
            repeat(3) {
                sock.send(DatagramPacket(payload, payload.size, group, 1900))
                Thread.sleep(120)
            }

            val deadline = SystemClock.elapsedRealtime() + 4000
            val buffer = ByteArray(4096)
            val seen = LinkedHashMap<String, SsdpEntry>()
            while (SystemClock.elapsedRealtime() < deadline) {
                sock.soTimeout = 600
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val ip = packet.address?.hostAddress ?: continue
                val text = String(packet.data, 0, packet.length)
                val headers = parseHeaders(text)
                val location = headers["location"]
                val key = location ?: "$ip|${headers["st"]}"
                if (!seen.containsKey(key)) {
                    seen[key] = SsdpEntry(ip, location, headers["server"], headers["st"])
                }
            }
            return seen.values.toList()
        } catch (e: Exception) {
            notes.add("SSDP 探测异常：${e.javaClass.simpleName}")
            return emptyList()
        } finally {
            runCatching { socketRef?.close() }
            runCatching { lock?.release() }
        }
    }

    private fun parseHeaders(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        text.lineSequence().drop(1).forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                val k = line.substring(0, idx).trim().lowercase()
                val v = line.substring(idx + 1).trim()
                if (k.isNotEmpty() && !map.containsKey(k)) map[k] = v
            }
        }
        return map
    }

    private fun fetchDescription(location: String): UpnpDevice? = try {
        val conn = URL(location).openConnection() as HttpURLConnection
        conn.connectTimeout = 1500
        conn.readTimeout = 2000
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "NetScope/1.0 UPnP/1.1")
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        parseUpnpXml(bytes)
    } catch (_: Exception) {
        null
    }

    private fun parseUpnpXml(bytes: ByteArray): UpnpDevice? = try {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(bytes), null)

        var friendly: String? = null
        var modelName: String? = null
        var modelNumber: String? = null
        var manufacturer: String? = null
        var deviceType: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "friendlyName" -> if (friendly == null) friendly = parser.nextText().trim()
                    "modelName" -> if (modelName == null) modelName = parser.nextText().trim()
                    "modelNumber" -> if (modelNumber == null) modelNumber = parser.nextText().trim()
                    "manufacturer" -> if (manufacturer == null) manufacturer = parser.nextText().trim()
                    "deviceType" -> if (deviceType == null) deviceType = parser.nextText().trim()
                }
            }
            event = parser.next()
        }

        val model = listOfNotNull(modelName, modelNumber)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .takeIf { it.isNotBlank() }

        val kind = when {
            deviceType?.contains("InternetGatewayDevice") == true -> DeviceKind.Gateway
            deviceType?.contains("MediaRenderer") == true -> DeviceKind.Tv
            deviceType?.contains("MediaServer") == true -> DeviceKind.Tv
            deviceType?.contains("Printer") == true -> DeviceKind.Printer
            deviceType?.contains("Basic") == true -> DeviceKind.Unknown
            else -> DeviceKind.Unknown
        }

        if (friendly == null && model == null && manufacturer == null) {
            null
        } else {
            UpnpDevice(friendly, model, manufacturer, kind)
        }
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------------- mDNS

    private suspend fun mdnsDiscover(): List<MdnsEntry> {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return emptyList()
        val out = mutableListOf<MdnsEntry>()

        MDNS_TYPES.forEach { (type, hintKind) ->
            val found = collectType(nsd, type)
            found.take(4).forEach { info ->
                val entry = resolve(nsd, info)
                if (entry != null) {
                    out.add(
                        if (entry.kind == DeviceKind.Unknown) entry.copy(kind = hintKind) else entry
                    )
                }
                delay(40)
            }
        }
        return out
    }

    private suspend fun collectType(nsd: NsdManager, type: String): List<NsdServiceInfo> {
        val found = Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { nsd.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                found.add(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }

        return try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            delay(MDNS_WINDOW_MS)
            runCatching { nsd.stopServiceDiscovery(listener) }
            found.toList()
        } catch (_: Exception) {
            runCatching { nsd.stopServiceDiscovery(listener) }
            emptyList()
        }
    }

    /**
     * 用 CompletableDeferred 而不是 CancellableContinuation：
     * resolveService 在部分机型上会重复回调，Deferred 的重复 complete 是安全的。
     */
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): MdnsEntry? {
        val deferred = CompletableDeferred<MdnsEntry?>()
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                deferred.complete(null)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                deferred.complete(toEntry(serviceInfo))
            }
        }
        return try {
            nsd.resolveService(info, listener)
            withTimeoutOrNull(1200) { deferred.await() }
        } catch (_: Exception) {
            null
        }
    }

    private fun toEntry(info: NsdServiceInfo): MdnsEntry? {
        @Suppress("DEPRECATION")
        val host = info.host?.hostAddress ?: return null
        val ip = host.substringBefore('%')
        if (ip.contains(':')) return null

        val attrs = runCatching { info.attributes }.getOrNull()

        fun txt(key: String): String? =
            attrs?.get(key)?.let { raw ->
                String(raw, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }

        val model = txt("md") ?: txt("model") ?: txt("usb_MDL") ?: txt("ty")
        val name = txt("fn") ?: info.serviceName
        val vendor = txt("manufacturer") ?: txt("mfg")

        return MdnsEntry(ip, name, model, vendor, DeviceKind.Unknown)
    }

    private companion object {

        const val MDNS_WINDOW_MS = 800L

        val PROBE_PORTS = listOf(
            80, 443, 22, 139, 445, 515, 631, 1883,
            5555, 7547, 8000, 8008, 8009, 8080, 9100, 62078
        )

        /** 仅这些端口走明文 HTTP，可安全抓取 Server 头与页面标题 */
        val HTTP_PORTS = listOf(80, 8000, 8080)

        val TITLE_REGEX = Regex(
            "<title[^>]*>(.*?)</title>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val TAG_REGEX = Regex("<[^>]+>")
        val WHITESPACE_REGEX = Regex("\\s+")
        val MODEL_REGEX = Regex("[A-Za-z]{1,6}[- ]?\\d{2,}[A-Za-z0-9+._-]*")
        val TITLE_SUFFIX_REGEX = Regex(
            "[\\s\\-_|·]+(登录|登入|首页|主页|管理页面|管理界面|login|log in|home|index)$",
            RegexOption.IGNORE_CASE
        )

        /** 跳转页 / 错误页的标题不携带设备信息，直接丢弃 */
        val JUMP_WORDS = listOf(
            "正在跳转", "跳转中", "请稍候", "redirect", "loading",
            "index of", "not found", "无法访问", "error", "403", "404"
        )

        val GENERIC_TITLES = setOf(
            "router", "login", "welcome", "home", "index", "dashboard",
            "web management", "configuration", "http server", "device",
            "登录", "设备管理", "路由器", "管理界面", "路由器设置", "首页"
        )

        /** 顺序即优先级：越具体的规则放在越前面，避免被通用词抢先命中。 */
        val HTTP_RULES = listOf(
            HttpRule(listOf("miwifi", "小米路由器", "xiaomi router"), "小米", DeviceKind.Gateway),
            HttpRule(listOf("synology", "diskstation", "群晖"), "Synology", DeviceKind.Unknown),
            HttpRule(listOf("qnap", "威联通"), "QNAP", DeviceKind.Unknown),
            HttpRule(listOf("hikvision", "海康"), "海康威视", DeviceKind.Camera),
            HttpRule(listOf("dahua", "大华"), "大华", DeviceKind.Camera),
            HttpRule(listOf("epson", "爱普生"), "Epson", DeviceKind.Printer),
            HttpRule(listOf("brother", "兄弟"), "Brother", DeviceKind.Printer),
            HttpRule(listOf("canon", "佳能"), "Canon", DeviceKind.Printer),
            HttpRule(listOf("hewlett-packard"), "HP", DeviceKind.Printer),
            HttpRule(listOf("tplink", "tp-link", "普联"), "TP-Link", DeviceKind.Gateway),
            HttpRule(listOf("tenda", "腾达"), "Tenda", DeviceKind.Gateway),
            HttpRule(listOf("mercury", "水星"), "水星", DeviceKind.Gateway),
            HttpRule(listOf("netgear", "网件"), "NETGEAR", DeviceKind.Gateway),
            HttpRule(listOf("asus", "asuswrt", "华硕"), "华硕", DeviceKind.Gateway),
            HttpRule(listOf("openwrt", "luci"), "OpenWrt", DeviceKind.Gateway),
            HttpRule(listOf("ubiquiti", "unifi"), "Ubiquiti", DeviceKind.Gateway),
            HttpRule(listOf("sonos"), "Sonos", DeviceKind.Speaker),
            HttpRule(listOf("xiaomi", "redmi", "小米"), "小米"),
            HttpRule(listOf("huawei", "honor", "华为", "荣耀"), "华为")
        )

        val MDNS_TYPES: List<Pair<String, DeviceKind>> = listOf(
            "_googlecast._tcp" to DeviceKind.Tv,
            "_airplay._tcp" to DeviceKind.Tv,
            "_raop._tcp" to DeviceKind.Speaker,
            "_ipp._tcp" to DeviceKind.Printer,
            "_printer._tcp" to DeviceKind.Printer,
            "_smb._tcp" to DeviceKind.Computer,
            "_workstation._tcp" to DeviceKind.Computer,
            "_hap._tcp" to DeviceKind.IoT,
            "_matter._tcp" to DeviceKind.IoT
        )
    }
}
