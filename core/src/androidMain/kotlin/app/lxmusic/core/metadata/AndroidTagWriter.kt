package app.lxmusic.core.metadata

import android.media.MediaMetadataRetriever
import app.lxmusic.core.download.AudioVerifier
import app.lxmusic.core.download.SinkHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File

/**
 * Android 标签写入。
 *
 * 文本字段由 Jaudiotagger 写；封面因为 `javax.imageio` 在 Dalvik 缺失，
 * 改由 [CoverFrameWriter] 直接注入 APIC / FLAC PICTURE 帧，再用独立解析器核验。
 */
class AndroidTagWriter(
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

/** Android 核验：MediaMetadataRetriever 做容器/时长层，独立解析器做标签层（F1）。 */
class AndroidAudioVerifier : AudioVerifier {
    private val metadataVerifier = MetadataVerifier()

    override suspend fun verifyAudio(handle: SinkHandle): Boolean = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(handle.filePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            duration > 0
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    override suspend fun verifyTags(handle: SinkHandle, expectation: TagExpectation): TagVerification {
        val base = metadataVerifier.verify(handle.filePath, expectation)
        val retrieverTitle = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(handle.filePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            } catch (t: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        if (base.ok && retrieverTitle.isNullOrBlank()) {
            return TagVerification(
                ok = false,
                failures = base.failures + "MediaMetadataRetriever 读不到 TITLE",
                actual = base.actual,
                detail = "系统媒体解析器未识别标签",
            )
        }
        return base
    }
}
