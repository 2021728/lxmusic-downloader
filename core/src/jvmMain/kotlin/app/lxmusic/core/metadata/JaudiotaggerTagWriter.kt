package app.lxmusic.core.metadata

import app.lxmusic.core.download.AudioVerifier
import app.lxmusic.core.download.SinkHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File

/**
 * 标签写入（大纲 2.4）：Jaudiotagger 只负责写文本字段，绝不用于回读自证。
 *
 * 封面统一由 [CoverFrameWriter] 在 `commit()` 之后按字节注入
 * （MP3 `APIC` / FLAC `PICTURE`），桌面与 Android 走同一条路径，
 * 从而彻底摆脱 `javax.imageio`（Dalvik 缺失）这一平台差异。
 *
 * 多艺术家策略：
 * - STANDARD：MP3 逐值 addField（ID3v2.4 多值帧），FLAC 重复 ARTIST 字段；
 * - COMPATIBILITY：单字段 `; ` 拼接（老旧播放器兼容）。
 */
class JaudiotaggerTagWriter(
    private val mode: () -> TagWriteMode = { TagWriteMode.STANDARD },
    private val coverDimension: () -> Int = { 600 },
) : TagWriter {

    override suspend fun write(handle: SinkHandle, metadata: TrackMetadata): TagWriteResult =
        withContext(Dispatchers.IO) {
            val file = File(handle.filePath)
            val audioFile = AudioFileIO.read(file)
            val tag = audioFile.tagOrCreateAndSetDefault
            val writeMode = mode()
            val isFlac = audioFile.audioHeader?.format?.contains("flac", ignoreCase = true) == true

            tag.setField(FieldKey.TITLE, metadata.title)
            tag.setField(FieldKey.ALBUM, metadata.album.ifBlank { "未知专辑" })
            tag.setField(
                FieldKey.ALBUM_ARTIST,
                metadata.albumArtist.ifBlank { metadata.artists.firstOrNull() ?: "未知艺术家" },
            )
            metadata.trackNumber?.let { runCatching { tag.setField(FieldKey.TRACK, it.toString()) } }
            metadata.discNumber?.let { runCatching { tag.setField(FieldKey.DISC_NO, it.toString()) } }
            metadata.year?.let { runCatching { tag.setField(FieldKey.YEAR, it) } }

            runCatching { tag.deleteField(FieldKey.ARTIST) }
            val artists = metadata.artists.ifEmpty { listOf("未知艺术家") }
            if (writeMode == TagWriteMode.STANDARD) {
                artists.forEach { tag.addField(FieldKey.ARTIST, it) }
            } else {
                tag.setField(FieldKey.ARTIST, artists.joinToString("; "))
            }

            metadata.lyricsLrc?.takeIf { it.isNotBlank() }?.let {
                runCatching { tag.setField(FieldKey.LYRICS, it) }
            }

            // 封面不再交给 ArtworkFactory（依赖 javax.imageio），commit 后统一注入
            runCatching { tag.deleteArtworkField() }
            audioFile.commit()

            val format = if (isFlac) TagFormat.FLAC else TagFormat.MP3
            val coverWritten = metadata.coverJpeg?.let { jpeg ->
                injectCoverIntoFile(file.absolutePath, format, jpeg, coverDimension())
            } ?: false

            TagWriteResult(
                expectation = TagExpectation(
                    title = metadata.title,
                    artistCount = artists.size,
                    album = metadata.album.ifBlank { "未知专辑" },
                    albumArtist = metadata.albumArtist.ifBlank { artists.first() },
                    hasCover = coverWritten,
                    hasLyrics = !metadata.lyricsLrc.isNullOrBlank(),
                    format = format,
                ),
                mode = writeMode,
                warnings = if (metadata.coverJpeg != null && !coverWritten) {
                    listOf("封面注入失败，已保留文本标签")
                } else {
                    emptyList()
                },
            )
        }
}

/** 桌面核验：结构检查 + 独立读取器回读（F1/F2 的桌面侧）。 */
class DesktopAudioVerifier : AudioVerifier {
    private val structural = StructuralAudioVerifier()
    private val metadataVerifier = MetadataVerifier()

    override suspend fun verifyAudio(handle: SinkHandle): Boolean = structural.verify(handle.filePath)

    override suspend fun verifyTags(handle: SinkHandle, expectation: TagExpectation): TagVerification =
        metadataVerifier.verify(handle.filePath, expectation)
}
