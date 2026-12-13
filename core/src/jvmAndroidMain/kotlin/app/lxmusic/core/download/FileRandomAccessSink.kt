package app.lxmusic.core.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/** 通用随机写（桌面与 Android 临时文件共用）。 */
class FileRandomAccessSink(private val file: File) : RandomAccessSink {
    private val raf = RandomAccessFile(file, "rw")

    override suspend fun writeAt(offset: Long, buffer: ByteArray, offsetInBuffer: Int, length: Int) =
        withContext(Dispatchers.IO) {
            raf.seek(offset)
            raf.write(buffer, offsetInBuffer, length)
        }

    override suspend fun flush() = withContext(Dispatchers.IO) { raf.fd.sync() }

    override suspend fun commit(finalSize: Long) = withContext(Dispatchers.IO) {
        raf.setLength(finalSize)
        raf.fd.sync()
        raf.close()
    }

    override suspend fun abort() = withContext(Dispatchers.IO) {
        runCatching { raf.close() }
        runCatching { file.delete() }
        Unit
    }
}
