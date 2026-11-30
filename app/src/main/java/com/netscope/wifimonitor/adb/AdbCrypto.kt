package com.netscope.wifimonitor.adb

import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec

/**
 * ADB 认证所需的密钥处理。
 *
 * 两个容易踩坑的点：
 *
 * 1) ADB 的公钥不是 OpenSSH 格式，而是 Android 自定义的 `RSAPublicKey` 结构，
 *    固定 524 字节：
 *      uint32  modulus_size_words  = 64
 *      uint32  n0inv               = -(n^-1 mod 2^32)
 *      uint32  modulus[64]         小端字数组
 *      uint32  rr[64]              = 2^4096 mod n，小端字数组
 *      uint32  exponent            = 65537
 *    再整体 Base64 并追加 " 注释"。
 *
 * 2) 设备的 AUTH TOKEN 已经是摘要值，签名时**不能再哈希一次**。
 *    必须用 NONEwithRSA 对「SHA1 DigestInfo 前缀 + token」直接做 PKCS#1 v1.5 签名。
 *    若用 SHA1withRSA，会变成对摘要再求摘要，设备一律拒绝。
 */
object AdbCrypto {

    private const val KEY_FILE = "adbkey"
    private const val MODULUS_WORDS = 64
    private const val ENCODED_SIZE = 524
    private const val MODULUS_BYTES = MODULUS_WORDS * 4

    /** DigestInfo(SHA-1)：对 20 字节 token 的签名前缀 */
    private val SHA1_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
        0x05, 0x00, 0x04, 0x14
    )

    /** DigestInfo(SHA-256)：部分新设备会下发 32 字节 token */
    private val SHA256_PREFIX = byteArrayOf(
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01,
        0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20
    )

    /** 读取或生成密钥对，私钥以 PKCS#8 持久化到应用私有目录。 */
    @Synchronized
    fun loadOrCreate(dir: File): KeyPair {
        val file = File(dir, KEY_FILE)
        if (file.exists()) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val privateKey = kf.generatePrivate(PKCS8EncodedKeySpec(file.readBytes()))
                val crt = privateKey as RSAPrivateCrtKey
                val publicKey = kf.generatePublic(
                    RSAPublicKeySpec(crt.modulus, crt.publicExponent)
                )
                if ((publicKey as RSAPublicKey).modulus.bitLength() == 2048) {
                    return KeyPair(publicKey, privateKey)
                }
            }
            // 损坏或位数不符时重新生成
            runCatching { file.delete() }
        }

        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val pair = generator.generateKeyPair()
        runCatching {
            dir.mkdirs()
            file.writeBytes(pair.private.encoded)
        }
        return pair
    }

    /** 生成 524 字节的 Android ADB 公钥结构。 */
    fun encodePublicKey(publicKey: RSAPublicKey): ByteArray {
        val n = publicKey.modulus
        val e = publicKey.publicExponent
        require(n.bitLength() <= 2048) { "仅支持 2048 位 RSA 密钥" }

        val two32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = two32.subtract(n.mod(two32).modInverse(two32)).mod(two32).toInt()

        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)

        val out = ByteArray(ENCODED_SIZE)
        var pos = 0

        writeIntLe(out, pos, MODULUS_WORDS)
        pos += 4
        writeIntLe(out, pos, n0inv.toInt())
        pos += 4

        System.arraycopy(toFixedLittleEndian(n, MODULUS_BYTES), 0, out, pos, MODULUS_BYTES)
        pos += MODULUS_BYTES

        System.arraycopy(toFixedLittleEndian(rr, MODULUS_BYTES), 0, out, pos, MODULUS_BYTES)
        pos += MODULUS_BYTES

        writeIntLe(out, pos, e.toInt())
        return out
    }

    /** 设备端展示的公钥字符串：Base64(524 字节) + " " + 注释。 */
    fun publicKeyString(publicKey: RSAPublicKey, comment: String): String =
        Base64.encodeToString(encodePublicKey(publicKey), Base64.NO_WRAP) + " " + comment

    /** 对 AUTH TOKEN 签名。token 本身即摘要，不能再哈希。 */
    fun signToken(privateKey: PrivateKey, token: ByteArray): ByteArray {
        val prefix = when (token.size) {
            32 -> SHA256_PREFIX
            else -> SHA1_PREFIX
        }
        val payload = ByteArray(prefix.size + token.size)
        System.arraycopy(prefix, 0, payload, 0, prefix.size)
        System.arraycopy(token, 0, payload, prefix.size, token.size)

        val signature = Signature.getInstance("NONEwithRSA")
        signature.initSign(privateKey)
        signature.update(payload)
        return signature.sign()
    }

    private fun toFixedLittleEndian(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        val bigEndian = ByteArray(size)
        if (raw.size >= size) {
            System.arraycopy(raw, raw.size - size, bigEndian, 0, size)
        } else {
            System.arraycopy(raw, 0, bigEndian, size - raw.size, raw.size)
        }
        val out = ByteArray(size)
        for (i in 0 until size) out[i] = bigEndian[size - 1 - i]
        return out
    }

    private fun writeIntLe(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
