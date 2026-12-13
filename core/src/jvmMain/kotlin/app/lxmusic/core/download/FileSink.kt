package app.lxmusic.core.download

import app.lxmusic.core.metadata.FilePlatform
import app.lxmusic.core.metadata.Naming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 桌面下载目标（大纲 2.6.2）：默认系统 Downloads，用户可改目录；
 * 渲染命名模板、过滤非法字符、同名追加 (1)(2)。
 */
class DesktopSinkFactory(
    private val rootDir: () -> File,
    private val template: () -> String,
    private val platform: FilePlatform = FilePlatform.WINDOWS,
    private val onPathChosen: (taskId: String, path: String) -> Unit = { _, _ -> },
) : SinkFactory {

    override suspend fun create(job: DownloadJob): SinkHandle = withContext(Dispatchers.IO) {
        val quality = job.metadata.quality ?: job.targetQuality
        val segments = Naming.render(
            template = template(),
            title = job.metadata.title,
            artists = job.metadata.artists,
            album = job.metadata.album,
            quality = quality,
            platform = platform,
            extension = Naming.extensionFor(quality),
        )

        // 断点续传：直接复用上次的文件（C3）
        val resume = job.resumePath?.let(::File)
        if (resume != null && resume.exists()) {
            onPathChosen(job.taskId, resume.absolutePath)
            return@withContext SinkHandle(FileRandomAccessSink(resume), resume.absolutePath)
        }

        val root = rootDir()
        val directory = File(root, segments.dropLast(1).joinToString(File.separator))
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("无法创建目录: ${directory.absolutePath}")
        }
        var target = File(directory, segments.last())
        var index = 0
        while (target.exists()) {
            index++
            target = File(directory, Naming.withConflictSuffix(segments.last(), index))
        }
        target.parentFile?.mkdirs()
        target.createNewFile()
        onPathChosen(job.taskId, target.absolutePath)
        SinkHandle(FileRandomAccessSink(target), target.absolutePath)
    }
}

/** 桌面 URL 校验/下载共用同一个平台客户端。 */
fun desktopHttpClient(): io.ktor.client.HttpClient = app.lxmusic.core.platform.platformHttpClient()
