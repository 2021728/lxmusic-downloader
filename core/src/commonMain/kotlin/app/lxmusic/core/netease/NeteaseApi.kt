package app.lxmusic.core.netease

import app.lxmusic.core.model.CoreJson
import app.lxmusic.core.model.MusicInfo
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class NeteaseException(message: String, val code: Int? = null) : Exception(message)

data class NeteaseAccount(val userId: Long, val nickname: String, val avatarUrl: String?)

/** 二维码登录会话：`content` 交给 [encodeQr] 渲染成二维码。 */
data class QrLogin(val key: String, val content: String)

sealed interface QrPollResult {
    data object Waiting : QrPollResult
    data object Scanned : QrPollResult
    data object Authorized : QrPollResult
    data object Expired : QrPollResult
    data class Failed(val code: Int, val message: String?) : QrPollResult
}

data class PlaylistSummary(
    val id: Long,
    val name: String,
    val trackCount: Int,
    val coverUrl: String?,
    val creatorNickname: String?,
)

data class NeteaseTrack(
    val id: Long,
    val name: String,
    val artists: List<String>,
    val album: String,
    val albumId: Long?,
    val coverUrl: String?,
    val durationMs: Long?,
) {
    /** 转成洛雪脚本可消费的 musicInfo（含网易云 ID，source = wy）。 */
    fun toMusicInfo(): MusicInfo = MusicInfo(
        buildJsonObject {
            put("name", name)
            put("singer", artists.joinToString("/"))
            put("albumName", album)
            put("albumId", albumId?.toString() ?: "")
            put("songmid", id.toString())
            put("source", "wy")
            put("interval", ((durationMs ?: 0L) / 1000).toString())
            coverUrl?.let { put("img", it) }
        },
    )
}

/**
 * 网易云 API：仅元数据、歌词、封面、歌单、账号（大纲 2.3.1）。
 * 任何情况下都不提供取音频 URL 的能力（A3）。
 */
class NeteaseApi(
    private val client: HttpClient,
    private val weapi: Weapi,
    private val baseUrl: String = "https://music.163.com",
) {
    private var cookie: String? = null
    private var csrf: String = ""

    val isLoggedIn: Boolean get() = cookie != null

    /** Cookie 导入：格式校验 + csrf 提取（D1）。 */
    fun setCookie(raw: String) {
        val normalized = raw.trim().removePrefix("Cookie:").trim()
        val pairs = normalized.split(';')
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
            }
            .toMap()
        val musicU = pairs["MUSIC_U"]
            ?: throw NeteaseException("Cookie 缺少 MUSIC_U，请从 music.163.com 复制完整 Cookie")
        if (musicU.length < 20) throw NeteaseException("MUSIC_U 长度异常，可能不是有效登录态")
        csrf = pairs["__csrf"] ?: ""
        cookie = if (csrf.isEmpty()) "MUSIC_U=$musicU" else "MUSIC_U=$musicU; __csrf=$csrf"
    }

    /** 只用于日志/诊断，永不输出 cookie 明文（J3）。 */
    fun describeSession(): String = if (cookie == null) "未登录" else "已登录(csrf=${if (csrf.isEmpty()) "无" else "有"})"

    suspend fun account(): NeteaseAccount? {
        val body = post("/weapi/w/nuser/account/get", buildJsonObject {})
        val profile = body.obj("profile") ?: return null
        return NeteaseAccount(
            userId = profile.longValue("userId") ?: 0L,
            nickname = profile.str("nickname").orEmpty(),
            avatarUrl = profile.str("avatarUrl"),
        )
    }

    suspend fun playlists(uid: Long): List<PlaylistSummary> {
        val body = post(
            "/weapi/user/playlist",
            buildJsonObject {
                put("uid", uid.toString())
                put("limit", "1000")
                put("offset", "0")
                put("includeVideo", "true")
                put("csrf_token", csrf)
            },
        )
        val arr = body["playlist"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it as? JsonObject }.mapNotNull { obj ->
            val id = obj.longValue("id") ?: return@mapNotNull null
            PlaylistSummary(
                id = id,
                name = obj.str("name").orEmpty(),
                trackCount = obj.longValue("trackCount")?.toInt() ?: 0,
                coverUrl = obj.str("coverImgUrl"),
                creatorNickname = (obj["creator"] as? JsonObject)?.str("nickname"),
            )
        }
    }

    suspend fun playlistDetail(id: Long): List<NeteaseTrack> {
        val body = post(
            "/weapi/v6/playlist/detail",
            buildJsonObject {
                put("id", id.toString())
                put("n", "1000")
                put("s", "8")
                put("csrf_token", csrf)
            },
        )
        val playlist = body.obj("playlist") ?: return emptyList()
        val tracks = playlist["tracks"] as? JsonArray ?: return emptyList()
        return tracks.mapNotNull { parseTrack(it as? JsonObject) }
    }

    /** 原文 + 翻译合并的 LRC（D5）。 */
    suspend fun lyric(songId: Long): String? {
        val body = post(
            "/weapi/song/lyric",
            buildJsonObject {
                put("id", songId.toString())
                put("lv", "-1")
                put("kv", "-1")
                put("tv", "-1")
                put("csrf_token", csrf)
            },
        )
        val original = (body["lrc"] as? JsonObject)?.str("lyric")
        val translated = (body["tlyric"] as? JsonObject)?.str("lyric")
        return LrcMerger.merge(original, translated)
    }

    suspend fun cover(url: String, size: Int = 600): ByteArray? = runCatching {
        client.get(url.substringBefore('?') + "?param=${size}y$size").bodyAsBytes()
    }.getOrNull()

    // ---------------- 二维码登录（D3） ----------------

    /** 申请二维码：返回 unikey 与供扫码的内容（本地生成二维码，不上传图片）。 */
    suspend fun qrCreate(): QrLogin {
        val raw = postRaw(
            "/weapi/login/qrcode/unikey",
            buildJsonObject {
                put("type", 1)
                put("csrf_token", csrf)
            },
        )
        val key = raw.json.str("unikey") ?: throw NeteaseException("未获取到二维码 key")
        return QrLogin(key = key, content = "$baseUrl/login?codekey=$key")
    }

    /**
     * 轮询扫码状态：800 过期 / 801 待扫码 / 802 已扫码待确认 / 803 授权成功。
     * 803 时从响应头收集 MUSIC_U 与 __csrf 并落为本会话 Cookie。
     */
    suspend fun qrPoll(key: String): QrPollResult {
        val raw = postRaw(
            "/weapi/login/qrcode/client/login",
            buildJsonObject {
                put("key", key)
                put("type", 1)
                put("csrf_token", csrf)
            },
            failOnErrorCode = false,
        )
        return when (val code = raw.json.longValue("code")?.toInt() ?: -1) {
            800 -> QrPollResult.Expired
            801 -> QrPollResult.Waiting
            802 -> QrPollResult.Scanned
            803 -> {
                val merged = mergeLoginCookie(raw.setCookies)
                if (merged == null) {
                    QrPollResult.Failed(code, "登录成功但响应里没有 MUSIC_U")
                } else {
                    cookie = merged
                    csrf = merged.substringAfter("__csrf=", "").substringBefore(';').trim()
                    QrPollResult.Authorized
                }
            }

            else -> QrPollResult.Failed(code, raw.json.str("message"))
        }
    }

    private fun mergeLoginCookie(setCookies: List<String>): String? {
        val pairs = setCookies.mapNotNull { raw ->
            val head = raw.substringBefore(';').trim()
            val idx = head.indexOf('=')
            if (idx <= 0) null else head.substring(0, idx).trim() to head.substring(idx + 1).trim()
        }.toMap()
        val musicU = pairs["MUSIC_U"] ?: return null
        val csrf = pairs["__csrf"].orEmpty()
        return if (csrf.isEmpty()) "MUSIC_U=$musicU" else "MUSIC_U=$musicU; __csrf=$csrf"
    }

    private fun parseTrack(obj: JsonObject?): NeteaseTrack? {
        obj ?: return null
        val id = obj.longValue("id") ?: return null
        val artists = (obj["ar"] as? JsonArray ?: obj["artists"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.str("name") }
            .orEmpty()
        val albumObj = obj["al"] as? JsonObject ?: obj["album"] as? JsonObject
        return NeteaseTrack(
            id = id,
            name = obj.str("name").orEmpty(),
            artists = artists,
            album = albumObj?.str("name").orEmpty(),
            albumId = albumObj?.longValue("id"),
            coverUrl = albumObj?.str("picUrl"),
            durationMs = obj.longValue("dt") ?: obj.longValue("duration"),
        )
    }

    private suspend fun post(path: String, payload: JsonObject): JsonObject =
        postRaw(path, payload).json

    private class RawResponse(val json: JsonObject, val setCookies: List<String>)

    private suspend fun postRaw(
        path: String,
        payload: JsonObject,
        failOnErrorCode: Boolean = true,
    ): RawResponse {
        val enc = weapi.encrypt(payload)
        val response = client.submitForm(
            url = baseUrl + path,
            formParameters = Parameters.build {
                append("params", enc.getValue("params"))
                append("encSecKey", enc.getValue("encSecKey"))
            },
        ) {
            header("Referer", "https://music.163.com")
            header("Origin", "https://music.163.com")
            header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36",
            )
            cookie?.let { header("Cookie", it) }
        }
        val text = response.bodyAsText()
        val setCookies = response.headers.getAll("Set-Cookie").orEmpty()

        val json = runCatching { CoreJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw NeteaseException("响应不是 JSON（HTTP ${response.status.value}，长度 ${text.length}）: ${text.take(120)}")
        val code = json.longValue("code")?.toInt() ?: 200
        // 二维码轮询用 800/801/802 表达状态，不能按错误处理
        if (failOnErrorCode && code != 200) throw NeteaseException("接口返回 code=$code", code)
        return RawResponse(json, setCookies)
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
}
