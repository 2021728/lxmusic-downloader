package app.lxmusic.core.metadata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 只读文件头，避免为核验把整首歌读进内存。 */
actual suspend fun readPrefix(path: String, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
    val file = File(path)
    if (!file.exists()) return@withContext ByteArray(0)
    file.inputStream().use { it.readNBytes(maxBytes) }
}
