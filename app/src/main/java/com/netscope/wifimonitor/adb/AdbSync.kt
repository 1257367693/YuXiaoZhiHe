package com.netscope.wifimonitor.adb

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/** 远端目录项 */
data class RemoteFile(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val mode: Int
)

/**
 * ADB sync 服务，负责文件列表 / 上传 / 下载 / 属性查询。
 *
 * sync 的帧格式是「4 字节 id + 4 字节小端长度 + 数据」，跑在一条 ADB stream 上。
 * 读方向的数据可能被拆到多个 WRTE 里，因此这里用 [SyncInput] 做了跨包缓冲。
 */
class AdbSync(private val connection: AdbConnection) : AutoCloseable {

    private val stream = connection.openStream("sync:")
    private val input = DataInputStream(SyncInput(stream))

    // ------------------------------------------------------------------ 列表

    @Throws(IOException::class)
    fun list(path: String): List<RemoteFile> {
        request(ID_LIST, path.toByteArray(Charsets.UTF_8))
        val result = mutableListOf<RemoteFile>()

        while (true) {
            val id = readId()
            when {
                id.contentEquals(ID_DENT) -> {
                    val mode = input.readIntLe()
                    val size = input.readIntLe().toLong() and 0xFFFFFFFFL
                    val time = input.readIntLe().toLong() and 0xFFFFFFFFL
                    val nameLen = input.readIntLe()
                    if (nameLen <= 0) break
                    val name = ByteArray(nameLen)
                    input.readFully(name)
                    val fileName = String(name, Charsets.UTF_8)
                    if (fileName == "." || fileName == "..") continue
                    result.add(
                        RemoteFile(
                            name = fileName,
                            path = joinPath(path, fileName),
                            isDirectory = isDirMode(mode),
                            size = size,
                            modifiedAt = time * 1000L,
                            mode = mode
                        )
                    )
                }

                id.contentEquals(ID_DONE) -> {
                    // DONE 之后还有 16 字节的占位字段
                    runCatching { input.skipBytes(16) }
                    break
                }

                id.contentEquals(ID_FAIL) -> {
                    throw AdbException(readFailMessage())
                }

                else -> throw AdbException("sync LIST 返回了未知帧")
            }
        }
        return result
    }

    // ------------------------------------------------------------------ 下载

    @Throws(IOException::class)
    fun recv(path: String, output: OutputStream): Long {
        connection.setReadTimeout(AdbConnection.TRANSFER_READ_TIMEOUT_MS)
        return try {
            recvInner(path, output)
        } finally {
            connection.resetReadTimeout()
        }
    }

    private fun recvInner(path: String, output: OutputStream): Long {
        request(ID_RECV, path.toByteArray(Charsets.UTF_8))
        var total = 0L

        while (true) {
            val id = readId()
            when {
                id.contentEquals(ID_DATA) -> {
                    val size = input.readIntLe()
                    if (size <= 0) continue
                    var remaining = size
                    val buffer = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size, remaining))
                        if (n < 0) throw AdbException("下载中断")
                        output.write(buffer, 0, n)
                        remaining -= n
                        total += n
                    }
                }

                id.contentEquals(ID_DONE) -> {
                    runCatching { input.skipBytes(4) }
                    break
                }

                id.contentEquals(ID_FAIL) -> throw AdbException(readFailMessage())
                else -> throw AdbException("sync RECV 返回了未知帧")
            }
        }
        output.flush()
        return total
    }

    // ------------------------------------------------------------------ 上传

    @Throws(IOException::class)
    fun send(
        path: String,
        mode: Int,
        source: InputStream,
        onProgress: ((Long) -> Unit)? = null
    ): Long {
        // 传输期间设备要落盘，确认包可能远慢于普通请求，先放宽读超时
        connection.setReadTimeout(AdbConnection.TRANSFER_READ_TIMEOUT_MS)
        try {
            // SEND 的参数是 "路径,十进制权限"
            val spec = "$path,$mode".toByteArray(Charsets.UTF_8)
            request(ID_SEND, spec)

            // 关键：sync SEND 成功时设备「不回任何应答帧」，只有失败才回 FAIL。
            // 因此这里绝不能等待 OKAY —— 设备永远不会发，只会一路卡到 socket 超时。
            var total = 0L
            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                writeDataFrame(buffer, n)
                total += n
                onProgress?.invoke(total)
            }
            writeDoneFrame()

            // DONE 之后设备才回 OKAY / FAIL。部分 adbd 要等文件落盘才回，
            // 超时不判失败，最后统一以 STAT 的真实大小为准。
            awaitSendAck()

            val remote = stat(path)
                ?: throw AdbException("上传失败：设备上找不到 $path，请检查目标目录是否可写")
            if (remote.size != total) {
                throw AdbException("上传不完整：设备侧 ${remote.size} 字节，本地 $total 字节")
            }
            return total
        } finally {
            connection.resetReadTimeout()
        }
    }

    // ------------------------------------------------------------------ 属性

    @Throws(IOException::class)
    fun stat(path: String): RemoteFile? {
        request(ID_STAT, path.toByteArray(Charsets.UTF_8))
        val id = readStatId()
        return when {
            id.contentEquals(ID_STAT) -> {
                val mode = input.readIntLe()
                val size = input.readIntLe().toLong() and 0xFFFFFFFFL
                val time = input.readIntLe().toLong() and 0xFFFFFFFFL
                RemoteFile(
                    name = path.substringAfterLast('/'),
                    path = path,
                    isDirectory = isDirMode(mode),
                    size = size,
                    modifiedAt = time * 1000L,
                    mode = mode
                )
            }

            id.contentEquals(ID_FAIL) -> null
            else -> null
        }
    }

    override fun close() {
        runCatching { stream.close() }
    }

    // ---------------------------------------------------------------- 内部实现

    private fun request(id: ByteArray, data: ByteArray) {
        val header = ByteArray(8)
        System.arraycopy(id, 0, header, 0, 4)
        putIntLe(header, 4, data.size)
        val frame = ByteArray(8 + data.size)
        System.arraycopy(header, 0, frame, 0, 8)
        System.arraycopy(data, 0, frame, 8, data.size)
        stream.write(frame)
    }

    /** 数据帧一次性写出，避免头和数据分两帧各走一轮确认，显著提升上传速度。 */
    private fun writeDataFrame(buffer: ByteArray, size: Int) {
        val frame = ByteArray(8 + size)
        System.arraycopy(ID_DATA, 0, frame, 0, 4)
        putIntLe(frame, 4, size)
        System.arraycopy(buffer, 0, frame, 8, size)
        stream.write(frame)
    }

    private fun writeDoneFrame() {
        val frame = ByteArray(8)
        System.arraycopy(ID_DONE, 0, frame, 0, 4)
        putIntLe(frame, 4, 0)
        stream.write(frame)
    }

    /**
     * 等待 DONE 的应答。
     *
     * 设备回 `OKAY`（8 字节，长度字段为 0）或 `FAIL`。
     * 少数 adbd 版本完全不回包，此时不视为失败 —— 由 STAT 校验兜底。
     */
    private fun awaitSendAck() {
        connection.setReadTimeout(SEND_ACK_TIMEOUT_MS)
        try {
            while (true) {
                val id = readId()
                when {
                    id.contentEquals(ID_OKAY) -> {
                        skipPayload()
                        return
                    }

                    id.contentEquals(ID_FAIL) -> throw AdbException(readFailMessage())
                    id.contentEquals(ID_QUIT) -> return
                    // 兼容：个别实现把空帧当心跳，忽略后继续等
                    else -> Unit
                }
            }
        } catch (_: SocketTimeoutException) {
            // 设备不回应答：交给 STAT 校验真实落盘结果
        }
    }

    /** 跳过一帧剩余的数据（OKAY/DONE 这类帧长度恒为 0，仅在异常实现下有内容）。 */
    private fun skipPayload() {
        val length = runCatching { input.readIntLe() }.getOrDefault(0)
        if (length in 1..MAX_SKIP) runCatching { input.skipBytes(length) }
    }

    /**
     * 读 STAT 前的帧 id，跳过可能残留的 `OKAY`。
     *
     * 若 [awaitSendAck] 超时返回，设备的 OKAY 可能稍后才到，
     * 这时它排在下一次请求的数据前面，必须丢弃而不是当成本次应答。
     */
    private fun readStatId(): ByteArray {
        while (true) {
            val id = readId()
            if (id.contentEquals(ID_OKAY) || id.contentEquals(ID_QUIT)) {
                skipPayload()
                continue
            }
            return id
        }
    }

    private fun readId(): ByteArray {
        val id = ByteArray(4)
        input.readFully(id)
        return id
    }

    private fun readFailMessage(): String {
        val length = input.readIntLe()
        if (length <= 0 || length > 4096) return "设备返回失败"
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun isDirMode(mode: Int): Boolean = (mode and 0xF000) == 0x4000

    private fun joinPath(parent: String, name: String): String =
        if (parent.endsWith("/")) "$parent$name" else "$parent/$name"

    private fun putIntLe(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    /** 把 ADB stream 的分包数据拼成连续字节流 */
    private class SyncInput(private val stream: AdbConnection.AdbStream) : InputStream() {

        private var buffer: ByteArray = ByteArray(0)
        private var position = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (position >= buffer.size) {
                val chunk = stream.read() ?: return -1
                if (chunk.isEmpty()) continue
                buffer = chunk
                position = 0
            }
            val n = minOf(len, buffer.size - position)
            System.arraycopy(buffer, position, b, off, n)
            position += n
            return n
        }
    }

    private companion object {
        val ID_STAT = "STAT".toByteArray(Charsets.US_ASCII)
        val ID_LIST = "LIST".toByteArray(Charsets.US_ASCII)
        val ID_SEND = "SEND".toByteArray(Charsets.US_ASCII)
        val ID_RECV = "RECV".toByteArray(Charsets.US_ASCII)
        val ID_DATA = "DATA".toByteArray(Charsets.US_ASCII)
        val ID_DONE = "DONE".toByteArray(Charsets.US_ASCII)
        val ID_OKAY = "OKAY".toByteArray(Charsets.US_ASCII)
        val ID_FAIL = "FAIL".toByteArray(Charsets.US_ASCII)
            val ID_DENT = "DENT".toByteArray(Charsets.US_ASCII)
        val ID_QUIT = "QUIT".toByteArray(Charsets.US_ASCII)

        /** 单次读源文件的块大小；实际写出时还会被 AdbStream 按协商帧长再切 */
        const val CHUNK_SIZE = 64 * 1024

        /** 等待 DONE 应答的上限；超时改由 STAT 校验 */
        const val SEND_ACK_TIMEOUT_MS = 20_000

        /** 单帧最多跳过的填充字节，防御异常长度 */
        const val MAX_SKIP = 64 * 1024
    }
}

private fun DataInputStream.readIntLe(): Int {
    val b0 = read()
    val b1 = read()
    val b2 = read()
    val b3 = read()
    if (b3 < 0) throw IOException("读取整数时连接已断开")
    return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
}
