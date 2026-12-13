package app.lxmusic.core.metadata

import app.lxmusic.core.download.SinkHandle
import app.lxmusic.core.model.Quality

/** 待写入的标签内容（全部来自网易云 API / 洛雪脚本 / 本地已有标签）。 */
data class TrackMetadata(
    val title: String,
    val artists: List<String>,
    val album: String,
    val albumArtist: String,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: String? = null,
    val coverJpeg: ByteArray? = null,
    val lyricsLrc: String? = null,
    val quality: Quality? = null,
)

/** 写入侧声明的期望值，供核验侧断言（F3 多艺术家计数）。 */
data class TagExpectation(
    val title: String,
    val artistCount: Int,
    val album: String,
    val albumArtist: String,
    val hasCover: Boolean,
    val hasLyrics: Boolean,
    val format: TagFormat,
)

enum class TagFormat { MP3, FLAC, UNKNOWN }

data class TagWriteResult(
    val expectation: TagExpectation,
    val mode: TagWriteMode,
    val warnings: List<String> = emptyList(),
)

/** 标签兼容模式（E1/E2：默认规范写法，兼容模式仅用于老旧播放器）。 */
enum class TagWriteMode {
    /** MP3: ID3v2.4 TPE1 空字节多值；FLAC: 重复 ARTIST 字段。 */
    STANDARD,

    /** MP3: ID3v2.3 + `; ` 扁平化；FLAC: 单字段 `; ` 拼接。 */
    COMPATIBILITY,
}

data class TagVerification(
    val ok: Boolean,
    val failures: List<String>,
    val actual: ParsedTags? = null,
    val detail: String? = null,
) {
    companion object {
        fun success(actual: ParsedTags) = TagVerification(true, emptyList(), actual)
        fun failure(reason: String, actual: ParsedTags? = null) =
            TagVerification(false, listOf(reason), actual, reason)
    }
}

interface TagWriter {
    suspend fun write(handle: SinkHandle, metadata: TrackMetadata): TagWriteResult
}

/** 独立解析出的标签视图（不依赖写入库）。 */
data class ParsedTags(
    val format: TagFormat,
    val title: String?,
    val artists: List<String>,
    val album: String?,
    val albumArtist: String?,
    val hasCover: Boolean,
    val hasLyrics: Boolean,
)

/** 读取文件头部字节（标签区 + 少量音频头），由平台层实现。 */
expect suspend fun readPrefix(path: String, maxBytes: Int): ByteArray
