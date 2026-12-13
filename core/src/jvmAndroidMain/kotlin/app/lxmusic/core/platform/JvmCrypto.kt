package app.lxmusic.core.platform

import app.lxmusic.core.netease.NeteaseCrypto
import app.lxmusic.core.source.LxUtils
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** JVM 侧密码学实现：同时服务洛雪脚本的 lx.utils 与网易云 WEAPI。 */
class JvmCrypto : LxUtils, NeteaseCrypto {

    private val random = SecureRandom()

    override fun md5(input: String): String = md5Hex(input.encodeToByteArray())

    override fun md5Hex(data: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    override fun randomAlnum(length: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return buildString { repeat(length) { append(chars[random.nextInt(chars.length)]) } }
    }

    override fun aesEncrypt(
        mode: String,
        padding: String,
        key: String,
        iv: String?,
        data: String,
        output: String,
    ): String {
        val keyBytes = key.encodeToByteArray().padKey()
        val cipherMode = mode.lowercase()
        val transformation = when {
            cipherMode.contains("cbc") -> "AES/CBC/PKCS5Padding"
            cipherMode.contains("ecb") -> "AES/ECB/PKCS5Padding"
            else -> "AES/CBC/PKCS5Padding"
        }
        val cipher = Cipher.getInstance(transformation)
        val spec = SecretKeySpec(keyBytes, "AES")
        if (transformation.contains("CBC")) {
            val ivBytes = (iv ?: "0102030405060708").encodeToByteArray().padKey()
            cipher.init(Cipher.ENCRYPT_MODE, spec, IvParameterSpec(ivBytes))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, spec)
        }
        val encrypted = cipher.doFinal(Base64.getDecoder().decode(data))
        return if (output.equals("hex", ignoreCase = true)) {
            encrypted.joinToString("") { "%02x".format(it) }
        } else {
            Base64.getEncoder().encodeToString(encrypted)
        }
    }

    override fun aesCbcBase64(data: ByteArray, key: ByteArray, iv: ByteArray): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return Base64.getEncoder().encodeToString(cipher.doFinal(data))
    }

    override fun rsaEncrypt(publicKey: String, data: String, output: String): String {
        val pem = publicKey
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        val spec = X509EncodedKeySpec(Base64.getDecoder().decode(pem))
        val key = KeyFactory.getInstance("RSA").generatePublic(spec)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(Base64.getDecoder().decode(data))
        return Base64.getEncoder().encodeToString(encrypted)
    }

    override fun rsaEncryptHex(data: ByteArray, modulusHex: String, exponentHex: String): String {
        val message = BigInteger(1, data)
        val exponent = BigInteger(exponentHex, 16)
        val modulus = BigInteger(modulusHex, 16)
        val encrypted = message.modPow(exponent, modulus)
        // 网易云只接受 128 字节（256 个十六进制字符）的 encSecKey；
        // 模数常量带前导 "00"（258 字符），按它补零会多出两位导致服务端拒绝。
        val hex = encrypted.toString(16)
        require(hex.length <= WEB_API_KEY_HEX_LENGTH) { "RSA 输出超长: ${hex.length}" }
        return hex.padStart(WEB_API_KEY_HEX_LENGTH, '0')
    }

    override fun zlibInflate(base64: ByteArray): ByteArray {
        val inflater = Inflater()
        inflater.setInput(base64)
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buffer)
            if (n == 0 && inflater.needsInput()) break
            out.write(buffer, 0, n)
        }
        inflater.end()
        return out.toByteArray()
    }

    override fun zlibDeflate(data: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(data)
        deflater.finish()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    override fun base64Decode(text: String): ByteArray = Base64.getDecoder().decode(text)
    override fun base64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private companion object {
        /** 1024 位模数对应的十六进制长度 */
        const val WEB_API_KEY_HEX_LENGTH = 256
    }

    private fun ByteArray.padKey(): ByteArray {
        val bytes = this
        return when {
            bytes.size == 16 || bytes.size == 24 || bytes.size == 32 -> bytes
            bytes.size > 16 -> bytes.copyOf(16)
            else -> bytes.copyOf(16)
        }
    }
}
