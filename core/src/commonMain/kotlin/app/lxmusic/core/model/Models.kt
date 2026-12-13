package app.lxmusic.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** 洛雪 musicInfo 的只读包装：保留原始 JSON（回传音源脚本时不得丢字段）。 */
data class MusicInfo(val raw: JsonObject) {

    private fun primitive(key: String): JsonPrimitive? = raw[key] as? JsonPrimitive

    private fun str(vararg keys: String): String? {
        for (k in keys) {
            val v = primitive(k)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            return v
        }
        return null
    }

    val name: String get() = str("name", "songname", "title").orEmpty()
    val rawSinger: String get() = str("singer", "artist").orEmpty()

    /** 多歌手：洛雪 `singer` 约定用 `/` 分隔，社区脚本亦有 `、` `,` `&`。 */
    val artists: List<String>
        get() = rawSinger.split('/', '、', ',', '&')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    val albumName: String get() = str("albumName", "album").orEmpty()
    val albumId: String? get() = str("albumId", "albumMid")
    val picUrl: String? get() = str("img", "pic", "picUrl")
    val source: String? get() = str("source")
    val songmid: String? get() = str("songmid", "id", "copyrightId")
    val interval: String get() = str("interval", "duration").orEmpty()

    fun encodeToString(): String = raw.toString()
}

/** 下载任务状态机（大纲 2.2.1）。 */
enum class DownloadState {
    QUEUED,
    PROBING,
    DOWNLOADING,
    PAUSED,
    VERIFYING_AUDIO,
    WRITING_TAGS,
    VERIFYING_TAGS,
    COMPLETED,
    FAILED,
    METADATA_VERIFY_FAILED,
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == METADATA_VERIFY_FAILED

    val isRunning: Boolean
        get() = this == PROBING || this == DOWNLOADING ||
            this == VERIFYING_AUDIO || this == WRITING_TAGS || this == VERIFYING_TAGS
}

/** 单次候选尝试的失败记录，落库到 fallbackLogJson（C5 要求逐候选原因）。 */
data class FallbackEntry(
    val sourceId: String,
    val quality: Quality,
    val reason: String,
    val at: Long = 0L,
)

data class ScriptSourceDeclaration(
    val key: String,
    val name: String,
    val type: String,
    val actions: List<String>,
    val qualities: List<String>,
)

/** 音源声明（来自脚本 inited 事件的 sources / qualitys / actions）。 */
data class ScriptDeclaration(
    val sources: Map<String, ScriptSourceDeclaration> = emptyMap(),
    val qualities: Set<String> = emptySet(),
    val actions: List<String> = emptyList(),
) {
    /** 该音源是否声明支持某档位（C6：不得请求未声明档位）。 */
    fun supports(sourceKey: String, quality: Quality): Boolean {
        val src = sources[sourceKey] ?: return false
        return src.qualities.any { Quality.fromLx(it) == quality }
    }

    fun qualitiesOf(sourceKey: String): List<Quality> =
        (sources[sourceKey]?.qualities ?: emptyList()).mapNotNull { Quality.fromLx(it) }

    /** 全局（不考虑具体源）是否声明了该档位 —— 用于入队静态预判（C7）。 */
    fun declaresAnywhere(quality: Quality): Boolean =
        sources.values.any { s -> s.qualities.any { Quality.fromLx(it) == quality } }
}

internal fun JsonElement?.asStringList(): List<String> {
    val arr = this as? JsonArray ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
}

/** 解析 inited 事件里的 data，容忍字段缺失与类型差异。 */
fun parseDeclaration(inited: JsonObject, fallbackName: String): ScriptDeclaration {
    val globalQualities = (inited["qualitys"] ?: inited["qualities"]).asStringList()
    val globalActions = inited["actions"].asStringList()

    val sources = mutableMapOf<String, ScriptSourceDeclaration>()
    (inited["sources"] as? JsonObject)?.forEach { (key, value) ->
        val obj = value as? JsonObject ?: return@forEach
        val perSourceQualities = obj["qualitys"].asStringList().ifEmpty { globalQualities }
        sources[key] = ScriptSourceDeclaration(
            key = key,
            name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: key,
            type = (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            actions = obj["actions"].asStringList().ifEmpty { globalActions },
            qualities = perSourceQualities,
        )
    }

    if (sources.isEmpty()) {
        // 部分脚本不发 sources，只用 qualitys + actions。
        sources["default"] = ScriptSourceDeclaration(
            key = "default",
            name = fallbackName,
            type = "music",
            actions = globalActions,
            qualities = globalQualities,
        )
    }

    return ScriptDeclaration(
        sources = sources,
        qualities = globalQualities.toSet(),
        actions = globalActions,
    )
}

internal val CoreJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

internal fun JsonObject.longOrNull(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
