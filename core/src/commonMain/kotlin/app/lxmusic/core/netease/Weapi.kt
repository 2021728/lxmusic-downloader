package app.lxmusic.core.netease

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 平台密码学能力（AES/RSA 在 JVM 与 Android 上都用 javax.crypto 实现）。 */
interface NeteaseCrypto {
    fun aesCbcBase64(data: ByteArray, key: ByteArray, iv: ByteArray): String
    fun rsaEncryptHex(data: ByteArray, modulusHex: String, exponentHex: String): String
    fun md5Hex(data: ByteArray): String
    fun randomAlnum(length: Int): String
}

/**
 * 网易云 WEAPI 加密（参考 ncm-android 的 Kotlin 原生移植，不嵌入 Node.js）。
 * 只用于元数据/歌词/歌单接口；音频 URL 一律走音源脚本（A3）。
 */
class Weapi(private val crypto: NeteaseCrypto) {

    fun encrypt(payload: JsonObject): Map<String, String> {
        val text = payload.toString()
        val secretKey = crypto.randomAlnum(16)
        val first = crypto.aesCbcBase64(text.encodeToByteArray(), PRESET_KEY.encodeToByteArray(), IV.encodeToByteArray())
        val second = crypto.aesCbcBase64(first.encodeToByteArray(), secretKey.encodeToByteArray(), IV.encodeToByteArray())
        val encSecKey = crypto.rsaEncryptHex(
            data = secretKey.reversed().encodeToByteArray(),
            modulusHex = MODULUS,
            exponentHex = PUB_EXPONENT,
        )
        return mapOf("params" to second, "encSecKey" to encSecKey)
    }

    fun cookiePayload(csrf: String, extra: Map<String, String> = emptyMap()): JsonObject = buildJsonObject {
        put("csrf_token", csrf)
        extra.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        private const val PRESET_KEY = "0CoJUm6Qyw8W8jud"
        private const val IV = "0102030405060708"
        private const val PUB_EXPONENT = "010001"
        private const val MODULUS =
            "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4" +
                "ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813" +
                "cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNullSafe()

internal fun JsonPrimitive.contentOrNullSafe(): String? =
    runCatching { if (isString) content else content }.getOrNull()?.takeIf { it.isNotEmpty() && it != "null" }

internal fun JsonObject.longValue(key: String): Long? =
    (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
