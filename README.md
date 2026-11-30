# 与晓之盒 · YuXiaoZhiHe

一个安卓端的小型网络工具箱：看清当前 WiFi 的全部链路参数，盯住实时上下行流量，摸清局域网里都有哪些设备，并对**已开启网络 ADB 的电视盒子**直接做文件浏览、上传下载与 APK 安装。

原生 Kotlin + Jetpack Compose 编写，Material You 动态取色，无第三方网络库、无根权限、无遥测。

<p>
<img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?logo=kotlin&logoColor=white">
<img alt="Compose" src="https://img.shields.io/badge/Jetpack%20Compose-BOM%202024.06-4285F4?logo=jetpackcompose&logoColor=white">
<img alt="minSdk" src="https://img.shields.io/badge/minSdk-26%20(Android%208.0)-3DDC84?logo=android&logoColor=white">
<img alt="targetSdk" src="https://img.shields.io/badge/targetSdk-34-3DDC84?logo=android&logoColor=white">
</p>

## 下载

[**前往 Releases 下载最新版 APK**](https://github.com/1257367693/YuXiaoZhiHe/releases/latest)——Android 8.0+，已签名。

> 若之前装过自行编译的 debug 版，需先卸载再安装（签名不同，无法覆盖）。

## 界面

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/connection.png" width="240"><br><sub>连接详情</sub></td>
    <td align="center"><img src="docs/screenshots/traffic.png" width="240"><br><sub>实时流量 · 测速 · Ping</sub></td>
    <td align="center"><img src="docs/screenshots/devices.png" width="240"><br><sub>局域网设备</sub></td>
  </tr>
</table>

## 功能

| 模块 | 能力 |
|---|---|
| **连接详情** | SSID、BSSID、信号强度（dBm + 分级 + 信号柱）、频段与信道、信道带宽、协议代际（WiFi 4/5/6/7）、加密方式、协商/接收/最大发送速率、中心频率 |
| **IP 配置** | IPv4、IPv6（多地址全列）、默认网关、DNS、接口名、计费类型 |
| **实时流量** | 秒级上下行速率、60 秒双线速率曲线、本次会话用量、开机以来 WiFi / 移动数据累计；前台服务维持采样，通知栏常驻显示当前速率 |
| **网络测速** | 下载 / 上传 / 延迟三项，内置 Cloudflare、清华镜像、阿里云三个节点，按时长截断，不限流量 |
| **网络诊断** | 自定义域名或 IP 的 Ping，真实调用 `/system/bin/ping`，展示逐包延迟与丢包统计 |
| **局域网设备** | 存活主机发现 + 设备型号识别 + 类型分类 + 开放端口；路由器自动置顶 |
| **ADB 文件管理** | 对 5555 端口开放调试的设备：目录浏览、上传、下载、删除、新建目录、APK 安装 |

## ADB 文件管理

这是本工程里工作量最大的一块——**没有依赖 `adb` 可执行文件，也没有引入任何第三方 ADB 库**，协议栈是用 Kotlin 从零实现的（`adb/` 目录，共四个文件）。

能力对齐常见的「电视盒子助手」类工具：

- 自动识别局域网中开放 5555 端口的设备，设备卡片上出现「文件管理」入口
- 进入后可像本地文件管理器一样逐级浏览 `/sdcard`（默认落点），支持上级目录、刷新、新建文件夹
- 从手机本机选择文件上传到盒子任意可写目录
- 把盒子上的文件下载回手机的 `Download` 目录
- 直接把 APK 装上：上传到 `/data/local/tmp` 后调用 `pm install`，安装结果回显成功或失败原因

### 协议实现要点

| 环节 | 实现方式 |
|---|---|
| 认证 | RSA 2048 密钥持久化到应用私有目录；公钥按 AOSP 的 524 字节格式编码（`len(64) · n0inv · modulus · rr · e`），其中 `n0inv = -n⁻¹ mod 2³²`、`rr = 2⁴⁰⁹⁶ mod n`；收到 `A_AUTH` 的 token 后按 PKCS#1 v1.5 + SHA-1 DigestInfo 直接签名，不经过 `Signature` 的摘要环节 |
| 握手 | `A_CNXN(version=0x01000001, maxdata=256KB)`，实际使用的单帧上限以设备回包协商值为准 |
| 流通道 | `A_OPEN / A_OKAY / A_WRTE / A_CLSE`，每个流独立 local-id 与 remote-id |
| 文件服务 | sync 子协议：`LIST` 遍历目录（`DENT` + `DONE`）、`RECV` 下载（`DATA` 分块）、`SEND` 上传（`DATA` + `DONE`）、`STAT` 校验 |

> **踩坑记录**：sync 的 `SEND` 之后设备**不会回 `OKAY`**。如果照文档习惯在发完 `SEND` 后读应答，就会一直阻塞到 socket 超时，表现为上传时 `read timeout`。`DONE` 同理，之后的收尾要靠一次 `STAT` 去校验实际写入的字节数，而不是等确认包。

### 使用前提

1. 目标设备（电视盒子 / 电视）已开启「开发者选项 → USB 调试 / 网络调试」，且 5555 端口可达
2. 首次连接时盒子上会弹出「允许 USB 调试吗」，需要勾选「一律允许」并确定
3. 手机与盒子处于同一局域网，且路由器未开启 AP 隔离

## 实现说明

### 连接信息（`data/WifiRepository.kt`）

`WifiManager.getConnectionInfo()` 自 API 31 起废弃，改用 `ConnectivityManager.registerDefaultNetworkCallback` 持续监听，在 `onCapabilitiesChanged` 中通过 `NetworkCapabilities.transportInfo` 取 `WifiInfo`；老机型回退到 `connectionInfo`。IP 部分走 `LinkProperties`：`linkAddresses` 分流 IPv4/IPv6 并剥掉 `%wlan0` 作用域后缀，`routes` 过滤 `isDefaultRoute` 取网关，`dnsServers` 取 DNS。

**信道带宽与加密方式 `WifiInfo` 本身不提供**，需要用 BSSID 去匹配 `ScanResult`，再解析 `capabilities` 字符串（例如 `[RSN-PSK+SAE-CCMP]` 对应 WPA2/WPA3 混合）。没有定位权限时这条路径会静默失败，字段显示 `-`，不会崩溃。

> 注意：`SSID` 与 `BSSID` 在 Android 12+ 需要「精确位置」权限**且**系统定位开关开启，否则返回 `<unknown ssid>` 与 `02:00:00:00:00:00`；若 `NEARBY_WIFI_DEVICES` 权限带 `neverForLocation` 标记，系统会直接按脱敏处理。此外，应用首次启动时若尚未进入前台，读取到的 SSID 也会被脱敏，因此代码里做了延迟补读 + `onResume` 重读。

### 实时速率（`data/TrafficMonitor.kt`）

`TrafficStats` 返回的是**开机以来的累计字节数**，所以速率 = 相邻两次采样的差值 ÷ 时间差，1 秒一次：

- WiFi 用量按 `总流量 − 移动网络流量` 计算（系统未开放「仅 WiFi」计数器）
- 计数器回绕时差值为负，直接丢弃该次采样
- 环形缓冲保留 60 个点用于绘制曲线
- 由 `service/TrafficService.kt` 前台服务维持，切后台不断流；从最近任务划掉应用即停止

### 设备发现（`data/DeviceScanner.kt`）

安卓**没有**读取路由器客户端列表的 API（那是 AP 侧数据），因此用多条路径并行补位，结果按 IP 合并：

| 路径 | 作用 | 型号识别能力 |
|---|---|---|
| ICMP 扫描（`/system/bin/ping`） | 发现存活 IP 与往返延迟 | 无 |
| SSDP / UPnP（`M-SEARCH` → 解析设备描述 XML） | 取 `manufacturer` / `modelName` / `modelNumber` / `deviceType` | **最强**，电视、路由、NAS、打印机基本准确 |
| mDNS（`NsdManager`） | 从 TXT 记录取 `md` / `model` / `ty` / `fn` | 较强，Chromecast、AirPlay、AirPrint 有效 |
| HTTP 指纹（`Server` 头 + 页面 `<title>`） | 补充路由器管理页、NAS、摄像头的厂商与型号 | 中等，对国产路由器尤其有效 |
| TCP 端口指纹（14 个常见端口） | 推断设备类型 | 弱，仅用于分类 |

> 明文 HTTP 指纹需要放行 `usesCleartextTraffic`，工程内已通过 `res/xml/network_security_config.xml` 限定只对局域网地址放行，不放开公网明文。

### 性能与手感

- 数据模型标注 `@Immutable`，列表使用 `items(key = { it.ip })`，避免无谓重组
- 扫描进度、信号柱、速率曲线均以 `animateFloatAsState` 平滑过渡
- 动态取色（Material You）在 Android 12+ 直接取壁纸色调，低版本回退到内置配色

## 权限说明

| 权限 | 用途 | 不授予的后果 |
|---|---|---|
| `ACCESS_FINE_LOCATION` | Android 12+ 读取 SSID / BSSID 与扫描结果 | SSID 显示「未知网络」，加密方式与带宽显示 `-` |
| `NEARBY_WIFI_DEVICES` | Android 13+ 读取 WiFi 相关结果 | 同上 |
| `CHANGE_WIFI_MULTICAST_STATE` | 接收 SSDP 组播 | 设备发现几乎失效 |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 测速、Ping、拉取 UPnP 描述、ADB 连接 | 核心功能不可用 |
| `POST_NOTIFICATIONS` | 前台服务常驻通知 | 速率照常采样，通知栏不显示 |
| `FOREGROUND_SERVICE_DATA_SYNC` | 后台持续采样 | 切后台即停止采样 |

## 构建

| 项 | 版本 |
|---|---|
| JDK | 17 |
| Android Gradle Plugin | 8.5.2 |
| Gradle | 8.7（已含 Wrapper） |
| Kotlin | 1.9.24 |
| Compose BOM | 2024.06.00 |
| compileSdk / targetSdk | 34 |
| minSdk | 26（Android 8.0） |

```bash
git clone https://github.com/1257367693/YuXiaoZhiHe.git
cd YuXiaoZhiHe

# 指定 SDK 路径（用 Android Studio 打开时会自动生成，可跳过）
echo "sdk.dir=/path/to/Android/Sdk" > local.properties

./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

也可以直接用 Android Studio 打开项目根目录，等待同步完成后 `Run`。

> **必须使用真机**：模拟器没有 WiFi 硬件，连接详情、设备发现、ADB 功能都无法验证。

首次启动请依次允许「位置信息」「附近设备」「通知」权限，并确认系统下拉栏里的定位开关已开启——这是 Android 12+ 读取 SSID 的硬性条件。

## 已知限制

以下均为**平台约束**，不是实现缺陷，产品层面也不做夸大：

- **局域网设备的 MAC 恒为空**：`/proc/net/arp` 自 Android 10 起被 SELinux 阻断，无 root 读不到 ARP 表，只能靠主动探测发现设备
- **本机 MAC 恒为 `02:00:00:00:00:00`**：Android 6 起的隐私设计，任何三方应用都拿不到真实值
- **随机 MAC 导致 OUI 反查失效**：Android 10+/iOS 默认对每个 SSID 使用随机 MAC，因此本工程不做 OUI 厂商推断，厂商信息只取设备自报
- **静默设备只能显示为「未知设备」**：手机、部分 IoT 不主动广播任何描述信息，只有一个存活 IP——这是诚实的结论，不做猜测性编造
- **路由器开启 AP 隔离时结果会显著偏少**
- **ADB 功能要求目标设备已主动开启调试端口**，不会也不应该去「猜」或绕过授权

## 目录结构

```
app/src/main/java/com/netscope/wifimonitor/
├── MainActivity.kt              运行时权限申请、前台服务启动
├── NetScopeViewModel.kt         连接 / 流量 / 扫描的状态聚合
├── ToolViewModel.kt             测速与 Ping 任务调度
├── AdbViewModel.kt              ADB 会话与文件操作调度
├── adb/
│   ├── AdbCrypto.kt             RSA 密钥生成、524 字节公钥编码、token 签名
│   ├── AdbConnection.kt         CNXN 握手、AUTH 认证、流通道管理
│   ├── AdbSync.kt               sync 子协议：LIST / RECV / SEND / STAT
│   └── AdbSession.kt            面向业务的封装（浏览、上传、下载、装 APK）
├── data/
│   ├── Models.kt                数据模型与状态机
│   ├── Fmt.kt                   速率 / 字节 / 时长格式化
│   ├── WifiRepository.kt        连接参数与 IP 采集
│   ├── TrafficMonitor.kt        秒级速率采样
│   ├── DeviceScanner.kt         ICMP + SSDP + mDNS + HTTP/端口指纹
│   └── NetTools.kt              测速（HTTP 流式读写）与 Ping
├── service/
│   └── TrafficService.kt        前台服务与常驻通知
└── ui/
    ├── MainScreen.kt            三页框架与页面切换动画
    ├── ConnectionScreen.kt      连接详情与 IP 配置
    ├── TrafficScreen.kt         速率、曲线、测速、Ping
    ├── DevicesScreen.kt         设备列表与扫描进度
    ├── FileBrowserScreen.kt     ADB 文件浏览器
    ├── Components.kt            卡片、信号柱、速率曲线等基础组件
    └── theme/Theme.kt           Material You 动态取色
```

## 合规声明

本工程**不包含**任何 WiFi 密码破解功能，也不计划加入。原因有两层，都是硬约束：

- **技术层面**：WPA2 破解需要抓取四次握手包，前提是网卡支持 monitor 模式与帧注入。安卓公开 API 没有原始帧访问能力；即便 root，绝大多数手机的 WiFi 芯片（高通 / 博通 / 联发科的 cnss 驱动）也不支持监听模式。WPA2-PBK 每个候选口令需 4096 次 HMAC-SHA1 迭代，手机算力也不足以支撑有意义的字典规模；WPA3-SAE 更让离线字典攻击基本失效。
- **法律层面**：未经授权访问他人网络，在中国违反《网络安全法》第 27 条，情节严重可触犯《刑法》第 285 条；专门制作、提供此类工具同样单独入罪。

需要找回**自己家**的 WiFi 密码时，正确做法是：系统「设置 → WLAN → 点击当前网络 → 分享」生成二维码，扫码即得明文（这是系统应用权限，三方 App 拿不到）；或者直接看路由器背面标签、登录路由器后台查看。做授权渗透测试请用 PC + 支持 monitor 模式的专用网卡，并留存书面授权。

## 许可

个人学习与自用为主。如需转载、分发或商用，请先联系作者。
