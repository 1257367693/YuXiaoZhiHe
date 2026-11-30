package com.netscope.wifimonitor.adb

import java.io.InputStream
import java.io.OutputStream

/**
 * 一个已建立的 ADB 会话，对外提供设备管理能力。
 *
 * 注意：底层 [AdbConnection] 采用单流模型，同一时刻只能存在一条 stream。
 * 因此每次文件操作都临时打开 `sync:` 并立即关闭，绝不在持有 sync 的同时去执行
 * shell 命令，否则消息会串流。
 */
class AdbSession(
    val host: String,
    val port: Int,
    val banner: String,
    private val connection: AdbConnection
) : AutoCloseable {

    /** 从设备 banner 里解析型号，取不到就退回 IP。 */
    val deviceModel: String by lazy {
        banner.split(';')
            .firstOrNull { it.startsWith("ro.product.model=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?: host
    }

    val deviceName: String by lazy {
        banner.split(';')
            .firstOrNull { it.startsWith("ro.product.name=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?: deviceModel
    }

    fun list(path: String): List<RemoteFile> = withSync { it.list(path) }

    fun stat(path: String): RemoteFile? = withSync { it.stat(path) }

    fun download(path: String, output: OutputStream): Long =
        withSync { it.recv(path, output) }

    /** 新建文件夹。用 mkdir -p 兼容已存在的情况。 */
    fun createDirectory(parent: String, name: String) {
        val full = joinPath(parent, name)
        connection.shell("mkdir -p ${quote(full)}")
    }

    fun delete(path: String) {
        connection.shell("rm -rf ${quote(path)}")
    }

    fun rename(path: String, newName: String) {
        val target = joinPath(path.substringBeforeLast('/', ""), newName)
        connection.shell("mv ${quote(path)} ${quote(target)}")
    }

    /**
     * 安装 APK：先推送到 /data/local/tmp，再用 pm install 安装。
     * 返回 pm 的原始输出，由调用方判断是否包含 Success。
     */
    fun installApk(source: InputStream, fileName: String): String {
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val remote = "/data/local/tmp/netscope_${System.currentTimeMillis()}_$safeName"

        withSync { it.send(remote, 33188, source) }

        val output = try {
            connection.shell("pm install -r -t -g ${quote(remote)}", timeoutMs = 240_000)
        } finally {
            runCatching { connection.shell("rm -f ${quote(remote)}", timeoutMs = 10_000) }
        }
        return output
    }

    /** 上传普通文件到指定目录，保留原文件名。 */
    fun uploadFile(directory: String, fileName: String, source: InputStream): String {
        val target = joinPath(directory, fileName)
        withSync { it.send(target, 33188, source) }
        return target
    }

    fun installedApps(): List<Pair<String, String>> {
        val raw = connection.shell("pm list packages -3", timeoutMs = 20_000)
        return raw.lineSequence()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("package:")) return@mapNotNull null
                val pkg = trimmed.removePrefix("package:")
                pkg to pkg
            }
            .sortedBy { it.first }
            .toList()
    }

    fun uninstall(packageName: String): String =
        connection.shell("pm uninstall ${quote(packageName)}", timeoutMs = 60_000)

    override fun close() {
        runCatching { connection.close() }
    }

    // ---------------------------------------------------------------- 工具

    private inline fun <T> withSync(block: (AdbSync) -> T): T {
        val sync = AdbSync(connection)
        try {
            return block(sync)
        } finally {
            runCatching { sync.close() }
        }
    }

    private fun joinPath(parent: String, name: String): String =
        if (parent == "/" || parent.isEmpty()) "/$name"
        else if (parent.endsWith("/")) "$parent$name"
        else "$parent/$name"

    private fun quote(value: String): String =
        "\"" + value.replace("\"", "\\\"") + "\""
}
