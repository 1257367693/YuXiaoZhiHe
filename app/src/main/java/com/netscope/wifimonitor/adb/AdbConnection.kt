package com.netscope.wifimonitor.adb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.util.zip.CRC32

class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * ADB over TCP 客户端。
 *
 * 采用「单流」模型：同一时刻只保持一个 stream（文件浏览、安装都是串行动作），
 * 因此消息分发不需要独立读线程，读写直接在当前线程完成，逻辑简单且不易死锁。
 */
class AdbConnection private constructor(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream,
    /** 设备 banner，形如 "device::ro.product.name=E900V22C;ro.product.model=..." */
    val banner: String,
    /** 设备在 CNXN 中通告的最大帧负载，写入必须按它切片，否则老设备会丢弃整帧 */
    private val peerMaxData: Int = MAX_DATA
) {

    private var nextLocalId = 1

    /** 当前生效的读超时（毫秒），大文件传输需要临时放宽 */
    private var currentReadTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS

    val isOpen: Boolean
        get() = socket.isConnected && !socket.isClosed

    /**
     * 调整 socket 读超时。
     *
     * `soTimeout` 同时约束「等下一帧」和「传输进行中的静默期」。
     * 推送大文件时设备要落盘，单个确认包可能远超连接超时，
     * 必须按操作类型放宽，否则会抛 SocketTimeoutException（read timeout）。
     */
    fun setReadTimeout(timeoutMs: Int) {
        currentReadTimeoutMs = timeoutMs
        runCatching { socket.soTimeout = timeoutMs }
    }

    fun resetReadTimeout() = setReadTimeout(DEFAULT_READ_TIMEOUT_MS)

    // ------------------------------------------------------------- 会话建立

    companion object {

        private const val A_CNXN = 0x4e584e43.toInt()
        private const val A_AUTH = 0x48545541.toInt()
        private const val A_OPEN = 0x4e45504f.toInt()
        private const val A_OKAY = 0x59414b4f.toInt()
        private const val A_CLSE = 0x45534c43.toInt()
        private const val A_WRTE = 0x45545257.toInt()
        private const val A_STLS = 0x534c5453.toInt()

        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        private const val VERSION = 0x01000000
        private const val MAX_DATA = 256 * 1024

        /** 空闲读超时：普通请求（列表、shell）够用 */
        const val DEFAULT_READ_TIMEOUT_MS = 10_000

        /** 传输超时：推送/下载期间设备可能长时间无应答（落盘、校验） */
        const val TRANSFER_READ_TIMEOUT_MS = 60_000

        private val EMPTY = ByteArray(0)

        /**
         * 建立连接并完成认证。
         *
         * 设备若首次见到本机公钥，会在屏幕上弹出「允许 USB 调试吗」，
         * 需要用户在电视/盒子上用遥控器确认，此调用会阻塞等待该确认。
         */
        @Throws(IOException::class)
        fun open(
            host: String,
            port: Int,
            keyPair: KeyPair,
            connectTimeoutMs: Int = 6_000,
            authTimeoutMs: Int = 60_000
        ): AdbConnection {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.soTimeout = DEFAULT_READ_TIMEOUT_MS
                socket.tcpNoDelay = true

                val connection = AdbConnection(
                    socket = socket,
                    input = socket.getInputStream(),
                    output = socket.getOutputStream(),
                    banner = ""
                )
                return connection.handshake(keyPair, authTimeoutMs)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw if (e is IOException) e else AdbException(e.message ?: "连接失败", e)
            }
        }
    }

    private fun handshake(keyPair: KeyPair, authTimeoutMs: Int): AdbConnection {
        // 认证可能停住等用户用遥控器确认授权，读超时必须覆盖整个认证窗口
        runCatching { socket.soTimeout = authTimeoutMs }

        // host banner 结尾必须是 \0
        send(A_CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray(Charsets.UTF_8))

        var signatureSent = false
        var publicKeySent = false
        val deadline = System.currentTimeMillis() + authTimeoutMs

        while (System.currentTimeMillis() < deadline) {
            val message = readMessage()
            when (message.command) {
                A_CNXN -> {
                    val banner = message.payload
                        .toString(Charsets.UTF_8)
                        .trimEnd('\u0000')
                    // arg1 是设备通告的最大帧负载，写入必须按它切片
                    val peerMax = message.arg1.takeIf { it in 4096..MAX_DATA } ?: MAX_DATA
                    return AdbConnection(socket, input, output, banner, peerMax)
                        .also { it.resetReadTimeout() }
                }

                A_AUTH -> when (message.arg0) {
                    AUTH_TOKEN -> {
                        val token = message.payload
                        when {
                            !signatureSent -> {
                                val signature = AdbCrypto.signToken(keyPair.private, token)
                                send(A_AUTH, AUTH_SIGNATURE, 0, signature)
                                signatureSent = true
                            }

                            !publicKeySent -> {
                                // 设备不认识本机密钥：把公钥发过去，触发设备端授权弹窗
                                val publicKey = AdbCrypto.publicKeyString(
                                    keyPair.public as java.security.interfaces.RSAPublicKey,
                                    "netscope@android"
                                )
                                send(
                                    A_AUTH,
                                    AUTH_RSAPUBLICKEY,
                                    0,
                                    (publicKey + "\u0000").toByteArray(Charsets.UTF_8)
                                )
                                publicKeySent = true
                            }

                            else -> throw AdbException("设备拒绝了本机密钥，请在电视上重新确认授权")
                        }
                    }

                    else -> throw AdbException("设备返回了不支持的认证类型")
                }

                A_STLS -> {
                    // 目标设备未启用 TLS；旧协议可直接忽略该消息继续明文通信
                }

                else -> {
                    // 其他消息在认证阶段无意义，忽略
                }
            }
        }
        throw AdbException("认证超时，请确认已在电视上点击「允许」")
    }

    // ---------------------------------------------------------------- 流操作

    fun shell(command: String, timeoutMs: Int = 15_000): String {
        val stream = openStream("shell:$command")
        return try {
            val buffer = ByteArrayOutputStream()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val chunk = stream.read() ?: break
                buffer.write(chunk)
            }
            buffer.toString("UTF-8")
        } finally {
            stream.close()
        }
    }

    /** 打开一个服务（"sync:"、"shell:xxx"）并返回可读写流。 */
    @Throws(IOException::class)
    fun openStream(service: String): AdbStream {
        val localId = nextLocalId++
        val payload = service.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        send(A_OPEN, localId, 0, payload)

        while (true) {
            val message = readMessage()
            when (message.command) {
                A_OKAY -> if (message.arg1 == localId) {
                    return AdbStream(localId, message.arg0, minOf(peerMaxData, MAX_DATA))
                }

                A_CLSE -> if (message.arg1 == localId) {
                    throw AdbException("设备拒绝打开服务：$service")
                }

                A_STLS -> Unit
                else -> Unit
            }
        }
    }

    inner class AdbStream(
        val localId: Int,
        val remoteId: Int,
        private val maxPayload: Int
    ) {
        private val inbox = ArrayDeque<ByteArray>()
        private var closed = false

        @Throws(IOException::class)
        fun write(data: ByteArray) {
            if (closed) throw AdbException("流已关闭")
            var offset = 0
            while (offset < data.size) {
                val size = minOf(maxPayload, data.size - offset)
                send(A_WRTE, localId, remoteId, data.copyOfRange(offset, offset + size))
                awaitWriteAck()
                offset += size
            }
        }

        /** 读一段数据；返回 null 表示对端已关闭流。 */
        @Throws(IOException::class)
        fun read(): ByteArray? {
            if (inbox.isNotEmpty()) return inbox.removeFirst()
            if (closed) return null
            while (true) {
                val message = readMessage()
                when {
                    message.command == A_WRTE && message.arg1 == localId -> {
                        send(A_OKAY, localId, remoteId, EMPTY)
                        return message.payload
                    }

                    message.command == A_CLSE && message.arg1 == localId -> {
                        closed = true
                        return null
                    }

                    message.command == A_OKAY && message.arg1 == localId -> Unit
                    else -> Unit
                }
            }
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching { send(A_CLSE, localId, remoteId, EMPTY) }
        }

        private fun awaitWriteAck() {
            while (true) {
                val message = readMessage()
                when {
                    message.command == A_OKAY && message.arg1 == localId -> return
                    message.command == A_WRTE && message.arg1 == localId -> {
                        inbox.add(message.payload)
                        send(A_OKAY, localId, remoteId, EMPTY)
                    }

                    message.command == A_CLSE && message.arg1 == localId -> {
                        closed = true
                        throw AdbException("对端在写入过程中关闭了连接")
                    }

                    else -> Unit
                }
            }
        }
    }

    fun close() {
        runCatching { socket.close() }
    }

    // ---------------------------------------------------------------- 帧编码

    private data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    @Synchronized
    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val header = ByteArray(24)
        putIntLe(header, 0, command)
        putIntLe(header, 4, arg0)
        putIntLe(header, 8, arg1)
        putIntLe(header, 12, payload.size)
        putIntLe(header, 16, crc32(payload))
        putIntLe(header, 20, command.inv())

        output.write(header)
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    }

    private fun readMessage(): AdbMessage {
        val header = ByteArray(24)
        readFully(header)

        val command = getIntLe(header, 0)
        val arg0 = getIntLe(header, 4)
        val arg1 = getIntLe(header, 8)
        val length = getIntLe(header, 12)
        val magic = getIntLe(header, 20)

        if (magic != command.inv()) {
            throw AdbException("ADB 帧校验失败，连接可能已损坏")
        }
        if (length < 0 || length > 4 * 1024 * 1024) {
            throw AdbException("ADB 帧长度异常：$length")
        }

        val payload = if (length > 0) ByteArray(length).also { readFully(it) } else EMPTY
        return AdbMessage(command, arg0, arg1, payload)
    }

    private fun readFully(buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) throw AdbException("连接被对端关闭")
            read += n
        }
    }

    private fun crc32(data: ByteArray): Int {
        if (data.isEmpty()) return 0
        return CRC32().apply { update(data) }.value.toInt()
    }

    private fun putIntLe(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun getIntLe(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
}
