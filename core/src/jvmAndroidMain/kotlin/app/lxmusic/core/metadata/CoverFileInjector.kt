package app.lxmusic.core.metadata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 文件级封面注入：读全文件 → [CoverFrameWriter] 改字节 → 原路径写回。
 *
 * 桌面与 Android 共用（两端都不再经过 `javax.imageio`）。
 *
 * @return 是否注入成功；失败时文件保持原样（先写临时文件再原子替换，避免写一半损坏）。
 */
suspend fun injectCoverIntoFile(
    path: String,
    format: TagFormat,
    jpeg: ByteArray,
    coverSize: Int,
): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val file = File(path)
        if (!file.exists()) return@runCatching false
        val injected = CoverFrameWriter.inject(file.readBytes(), format, jpeg, coverSize, coverSize)
            ?: return@runCatching false
        val temp = File(file.parentFile, file.name + ".cover.tmp")
        temp.writeBytes(injected)
        if (!temp.renameTo(file)) {
            file.writeBytes(injected)
            temp.delete()
        }
        true
    }.getOrDefault(false)
}
