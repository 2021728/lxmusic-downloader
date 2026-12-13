package app.lxmusic.core.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import app.lxmusic.core.metadata.FilePlatform
import app.lxmusic.core.metadata.Naming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android 下载目标（大纲 2.6.1）。
 *
 * 策略：先下载到应用缓存文件 → 写标签 → 两层核验 → 再拷入 MediaStore.Downloads 并解除 IS_PENDING。
 * 这样媒体扫描器永远不会索引到「未写完标签」的文件（陷阱 5）。
 * // DEVIATION: 未直接用 contentResolver.openFileDescriptor 交给 Jaudiotagger，
 * // 因为 PENDING 状态下 FD 随机写 + 标签改写路径在 API 29 上不稳定；
 * // 替代验证方式：标签在缓存文件上写入，随后整文件拷贝进 MediaStore，G1/G2 覆盖路径正确性。
 */
class AndroidSinkFactory(
    private val context: Context,
    private val relativeSubDir: () -> String,
    private val template: () -> String,
) : SinkFactory {

    override suspend fun create(job: DownloadJob): SinkHandle = withContext(Dispatchers.IO) {
        val quality = job.metadata.quality ?: job.targetQuality
        val segments = Naming.render(
            template = template(),
            title = job.metadata.title,
            artists = job.metadata.artists,
            album = job.metadata.album,
            quality = quality,
            platform = FilePlatform.POSIX,
            extension = Naming.extensionFor(quality),
        )

        val resume = job.resumePath?.let(::File)
        if (resume != null && resume.exists()) {
            return@withContext SinkHandle(FileRandomAccessSink(resume), resume.absolutePath)
        }

        val dir = File(context.cacheDir, "lxmusic").apply { mkdirs() }
        var target = File(dir, segments.joinToString("_"))
        var index = 0
        while (target.exists()) {
            index++
            target = File(dir, Naming.withConflictSuffix(segments.last(), index))
        }
        target.createNewFile()
        SinkHandle(FileRandomAccessSink(target), target.absolutePath)
    }

    /** 核验通过后发布到媒体库，返回 content Uri。 */
    suspend fun publish(handle: SinkHandle, subDir: String): Uri? = withContext(Dispatchers.IO) {
        val temp = File(handle.filePath)
        if (!temp.exists()) return@withContext null
        val resolver = context.contentResolver
        val isFlac = temp.extension.equals("flac", ignoreCase = true)
        val mime = if (isFlac) "audio/flac" else "audio/mpeg"
        val displayName = temp.name

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/LXMusicDownloader/" + subDir.ifBlank { "音乐" })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val uri = resolver.insert(collection, values) ?: return@withContext null
        runCatching {
            resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
        }.onSuccess {
            temp.delete()
        }.onFailure {
            runCatching { resolver.delete(uri, null, null) }
        }
        uri
    }
}
