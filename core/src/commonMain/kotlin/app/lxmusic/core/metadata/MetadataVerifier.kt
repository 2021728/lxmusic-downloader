package app.lxmusic.core.metadata

/** 第二层核验：独立读取器回读关键字段并与写入声明比对（F3）。 */
class MetadataVerifier(
    private val reader: (ByteArray) -> ParsedTags? = IndependentTagReader::parse,
) {

    suspend fun verify(path: String, expectation: TagExpectation, prefixBytes: Int = 2 * 1024 * 1024): TagVerification {
        val bytes = runCatching { readPrefix(path, prefixBytes) }.getOrNull()
            ?: return TagVerification.failure("无法读取文件头")
        val parsed = reader(bytes) ?: return TagVerification.failure("未找到 ID3 / VorbisComment 标签区")

        val failures = mutableListOf<String>()

        if (parsed.title.isNullOrBlank()) failures += "TITLE 为空"
        else if (parsed.title.trim() != expectation.title.trim()) {
            failures += "TITLE 不一致: 读到「${parsed.title}」期望「${expectation.title}」"
        }

        if (parsed.artists.size != expectation.artistCount) {
            failures += "${parsed.format} ARTIST 读到 ${parsed.artists.size} 个值，" +
                "期望 ${expectation.artistCount} 个（实际: ${parsed.artists.joinToString(" | ")}）"
        }

        if (parsed.album.isNullOrBlank()) failures += "ALBUM 缺失"
        if (parsed.albumArtist.isNullOrBlank()) {
            failures += "ALBUMARTIST 缺失（合辑会被拆成多张专辑，陷阱 4）"
        }
        if (expectation.hasCover && !parsed.hasCover) failures += "未读到内嵌封面"
        if (expectation.hasLyrics && !parsed.hasLyrics) failures += "未读到内嵌歌词"

        return if (failures.isEmpty()) TagVerification.success(parsed)
        else TagVerification(false, failures, parsed, failures.joinToString("；"))
    }
}

/** 第一层核验：容器 + 音频流。 */
class StructuralAudioVerifier {
    suspend fun verify(path: String): Boolean {
        val bytes = runCatching { readPrefix(path, 64 * 1024) }.getOrNull() ?: return false
        return IndependentTagReader.structurallyPlayable(bytes)
    }
}
