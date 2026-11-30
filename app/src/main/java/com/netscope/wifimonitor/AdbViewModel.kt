package com.netscope.wifimonitor

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netscope.wifimonitor.adb.AdbConnection
import com.netscope.wifimonitor.adb.AdbCrypto
import com.netscope.wifimonitor.adb.AdbSession
import com.netscope.wifimonitor.adb.RemoteFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface AdbPhase {
    data object Idle : AdbPhase
    data class Connecting(val hint: String) : AdbPhase
    data class Connected(val model: String) : AdbPhase
    data class Failed(val reason: String) : AdbPhase
}

const val ADB_DEFAULT_PATH = "/sdcard"

data class AdbUiState(
    val phase: AdbPhase = AdbPhase.Idle,
    val path: String = ADB_DEFAULT_PATH,
    val entries: List<RemoteFile> = emptyList(),
    val loading: Boolean = false,
    val busy: String? = null,
    val message: String? = null,
    val history: List<String> = emptyList()
)

class AdbViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(AdbUiState())
    val state: StateFlow<AdbUiState> = _state.asStateFlow()

    private var session: AdbSession? = null

    val isConnected: Boolean
        get() = session != null

    // ---------------------------------------------------------------- 连接

    fun connect(host: String, port: Int = 5555) {
        if (session != null) return
        val current = _state.value.phase
        if (current is AdbPhase.Connecting) return

        viewModelScope.launch {
            _state.update {
                it.copy(
                    phase = AdbPhase.Connecting("正在连接 $host:$port"),
                    message = null,
                    busy = null
                )
            }
            try {
                val created = withContext(Dispatchers.IO) {
                    val keyDir = File(getApplication<Application>().filesDir, "adb")
                    val keyPair = AdbCrypto.loadOrCreate(keyDir)
                    val connection = AdbConnection.open(
                        host = host,
                        port = port,
                        keyPair = keyPair,
                        connectTimeoutMs = 6_000,
                        authTimeoutMs = 90_000
                    )
                    AdbSession(host, port, connection.banner, connection)
                }
                session = created
                _state.update {
                    it.copy(phase = AdbPhase.Connected(created.deviceModel))
                }
                listPath(ADB_DEFAULT_PATH)
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        phase = AdbPhase.Failed(
                            e.message ?: "连接失败，请确认电视已开启 ADB 调试并允许本机"
                        )
                    )
                }
            }
        }
    }

    fun disconnect() {
        val current = session
        session = null
        _state.value = AdbUiState()
        viewModelScope.launch(Dispatchers.IO) { current?.close() }
    }

    fun retry(host: String, port: Int = 5555) {
        disconnect()
        connect(host, port)
    }

    // -------------------------------------------------------------- 目录浏览

    fun listPath(path: String) {
        val active = session ?: return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, message = null) }
            try {
                val entries = withContext(Dispatchers.IO) { active.list(path) }
                val sorted = entries.sortedWith(
                    compareByDescending<RemoteFile> { it.isDirectory }
                        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                )
                _state.update { current ->
                    current.copy(
                        path = path,
                        entries = sorted,
                        loading = false,
                        history = (current.history + path).distinct().takeLast(20)
                    )
                }
            } catch (e: Exception) {
                // 某些目录（/data、/system）无权限，属正常现象
                _state.update {
                    it.copy(
                        loading = false,
                        message = "无法打开该目录：${e.message ?: "权限不足"}"
                    )
                }
            }
        }
    }

    fun goUp() {
        val current = _state.value.path
        if (current == "/" || current.isEmpty()) return
        val parent = current.substringBeforeLast('/', "")
            .ifEmpty { "/" }
        listPath(parent)
    }

    fun refresh() = listPath(_state.value.path)

    // ---------------------------------------------------------------- 上传

    fun upload(uris: List<Uri>) {
        val active = session ?: return
        if (uris.isEmpty()) return
        val directory = _state.value.path

        viewModelScope.launch {
            var success = 0
            var failed = 0
            for ((index, uri) in uris.withIndex()) {
                val name = queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}"
                _state.update {
                    it.copy(busy = "上传中 ${index + 1}/${uris.size}：$name")
                }
                try {
                    withContext(Dispatchers.IO) {
                        val input = getApplication<Application>().contentResolver
                            .openInputStream(uri) ?: error("无法读取所选文件")
                        input.use { active.uploadFile(directory, name, it) }
                    }
                    success++
                } catch (e: Exception) {
                    failed++
                }
            }
            _state.update {
                it.copy(
                    busy = null,
                    message = buildString {
                        append("上传完成：成功 $success")
                        if (failed > 0) append("，失败 $failed")
                    }
                )
            }
            listPath(directory)
        }
    }

    // ------------------------------------------------------------ 安装 APK

    fun installApk(uri: Uri) {
        val active = session ?: return
        val name = queryDisplayName(uri) ?: "package.apk"

        viewModelScope.launch {
            _state.update { it.copy(busy = "正在推送 $name …") }
            try {
                val output = withContext(Dispatchers.IO) {
                    val input = getApplication<Application>().contentResolver
                        .openInputStream(uri) ?: error("无法读取 APK 文件")
                    input.use { active.installApk(it, name) }
                }
                _state.update {
                    it.copy(
                        busy = null,
                        message = buildInstallMessage(name, output)
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(busy = null, message = "安装失败：${e.message}")
                }
            }
        }
    }

    private fun buildInstallMessage(name: String, output: String): String {
        val text = output.trim()
        return when {
            text.contains("Success", ignoreCase = true) -> "已安装：$name"
            text.contains("INSTALL_FAILED_ALREADY_EXISTS") -> "该应用已安装，本次为覆盖安装失败"
            text.contains("INSTALL_FAILED_VERSION_DOWNGRADE") -> "版本低于已安装版本，无法降级安装"
            text.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE") -> "设备存储空间不足"
            text.contains("INSTALL_FAILED_INVALID_APK") -> "APK 文件损坏或不兼容"
            text.contains("INSTALL_FAILED_OLDER_SDK") -> "APK 要求的系统版本低于设备"
            text.contains("INSTALL_PARSE_FAILED_NO_CERTIFICATES") -> "APK 未签名"
            text.contains("Permission Denial") -> "权限不足，请确认设备已 root 或允许安装"
            text.isBlank() -> "安装命令无输出，请在电视上确认是否已安装"
            else -> text.lineSequence().lastOrNull { it.isNotBlank() } ?: text.take(200)
        }
    }

    // ------------------------------------------------------------ 删除 / 新建

    fun delete(entry: RemoteFile) {
        val active = session ?: return
        val directory = _state.value.path
        viewModelScope.launch {
            _state.update { it.copy(busy = "正在删除 ${entry.name}") }
            try {
                withContext(Dispatchers.IO) { active.delete(entry.path) }
                _state.update { it.copy(busy = null, message = "已删除：${entry.name}") }
                listPath(directory)
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "删除失败：${e.message}") }
            }
        }
    }

    fun createDirectory(name: String) {
        val active = session ?: return
        if (name.isBlank()) return
        val directory = _state.value.path
        viewModelScope.launch {
            _state.update { it.copy(busy = "正在创建 $name") }
            try {
                withContext(Dispatchers.IO) { active.createDirectory(directory, name.trim()) }
                _state.update { it.copy(busy = null, message = "已创建文件夹：$name") }
                listPath(directory)
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "创建失败：${e.message}") }
            }
        }
    }

    // ---------------------------------------------------------------- 下载

    fun download(entry: RemoteFile) {
        val active = session ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = "正在下载 ${entry.name}") }
            try {
                val where = withContext(Dispatchers.IO) { saveToDownloads(active, entry) }
                _state.update {
                    it.copy(busy = null, message = "已保存到 $where")
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "下载失败：${e.message}") }
            }
        }
    }

    private fun saveToDownloads(active: AdbSession, entry: RemoteFile): String {
        val resolver = getApplication<Application>().contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, entry.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/NetScope"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法在 Download 目录创建文件")
            resolver.openOutputStream(uri)?.use { active.download(entry.path, it) }
                ?: error("无法写入文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Download/NetScope/${entry.name}"
        } else {
            val dir = File(
                getApplication<Application>().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "NetScope"
            ).apply { mkdirs() }
            val file = File(dir, entry.name)
            file.outputStream().use { active.download(entry.path, it) }
            file.absolutePath
        }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { session?.close() }
        session = null
    }

    // ---------------------------------------------------------------- 工具

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        val resolver = getApplication<Application>().contentResolver
        var name: String? = null
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(index)
            }
        }
        name ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()
}
