package app.lxmusic.core.source

import app.lxmusic.core.model.Quality
import kotlinx.serialization.json.JsonObject

/** 洛雪协议事件名（脚本侧 `lx.EVENT_NAMES`）。 */
object LxEvents {
    const val REQUEST = "request"
    const val INITED = "inited"
    const val RESPONSE = "response"
    const val UPDATE_ALERT = "updateAlert"
}

/** 脚本运行环境标识，部分脚本按此分支取不同接口。 */
enum class LxEnv(val value: String) {
    DESKTOP("desktop"),
    MOBILE("mobile"),
}

enum class SourceStatus {
    /** 已导入但尚未加载。 */
    IDLE,
    LOADING,
    READY,
    /** 脚本自身抛错 / 未按时 inited。 */
    ERROR,
    /** 脚本能跑但缺少必要声明（如无 musicUrl action）。 */
    INCOMPATIBLE,
    DISABLED,
}

data class SourceRuntimeInfo(
    val id: String,
    val name: String,
    val version: String? = null,
    val author: String? = null,
    val status: SourceStatus = SourceStatus.IDLE,
    val statusDetail: String? = null,
    val declaration: app.lxmusic.core.model.ScriptDeclaration? = null,
    val lastSuccessAt: Long? = null,
    val consecutiveFailures: Int = 0,
)

/** 音源宿主对外抛出的错误：包含脚本名与阶段，便于 UI 直接展示（J2）。 */
class SourceException(
    val sourceId: String,
    val stage: String,
    message: String,
    cause: Throwable? = null,
) : Exception("[$sourceId][$stage] $message", cause)

/** 向脚本注入的最小宿主工具集（crypto/zlib 等），实现放平台层。 */
interface LxUtils {
    fun md5(input: String): String
    fun randomBytes(size: Int): ByteArray

    /**
     * AES 加密，返回 base64 或 hex。
     * mode: "ecb" / "cbc"; padding: "pkcs7" / "nopadding"; key 长度 16/24/32。
     */
    fun aesEncrypt(
        mode: String,
        padding: String,
        key: String,
        iv: String?,
        data: String,
        output: String,
    ): String

    /** RSA 公钥加密（pkcs1 / no padding），key 支持 PEM 或裸 base64。 */
    fun rsaEncrypt(publicKey: String, data: String, output: String): String

    fun zlibInflate(base64: ByteArray): ByteArray
    fun zlibDeflate(data: ByteArray): ByteArray
    fun base64Decode(text: String): ByteArray
    fun base64Encode(bytes: ByteArray): String
}

/** 一次 musicUrl 请求的输入。 */
data class UrlRequest(
    val source: String,
    val quality: Quality,
    val musicInfo: JsonObject,
    val type: String?,
)
