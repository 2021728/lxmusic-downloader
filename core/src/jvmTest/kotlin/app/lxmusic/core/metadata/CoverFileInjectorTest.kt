package app.lxmusic.core.metadata

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 文件级封面注入：桌面与 Android 共用的落盘路径。 */
class CoverFileInjectorTest {

    private val dir = File(System.getProperty("java.io.tmpdir"), "lxmusic-cover-test").apply { mkdirs() }
    private val jpeg = ByteArray(96) { (it % 251).toByte() }

    @AfterTest
    fun clean() {
        dir.listFiles()?.forEach { it.delete() }
    }

    @Test
    fun injectsCoverIntoFlacFileOnDisk() = runBlocking {
        val file = File(dir, "sample.flac")
        file.writeBytes(flacFile(listOf("TITLE=晴天", "ARTIST=周杰伦", "ARTIST=杨瑞代", "ALBUM=叶惠美", "ALBUMARTIST=周杰伦")))

        val ok = injectCoverIntoFile(file.absolutePath, TagFormat.FLAC, jpeg, 600)
        assertTrue(ok, "文件级注入应成功")

        val parsed = IndependentTagReader.parse(file.readBytes())
        assertNotNull(parsed)
        assertEquals("晴天", parsed.title)
        assertEquals(2, parsed.artists.size)
        assertTrue(parsed.hasCover, "落盘后仍应被独立解析器读到封面")

        // 不得留下临时文件
        assertTrue(dir.listFiles()?.none { it.name.endsWith(".cover.tmp") } ?: true)
    }

    @Test
    fun injectsCoverIntoMp3FileOnDisk() = runBlocking {
        val file = File(dir, "sample.mp3")
        file.writeBytes(id3File())
        assertTrue(injectCoverIntoFile(file.absolutePath, TagFormat.MP3, jpeg, 600))
        assertTrue(IndependentTagReader.parse(file.readBytes())?.hasCover == true)
    }

    @Test
    fun returnsFalseForMissingFile() = runBlocking {
        val ok = injectCoverIntoFile(File(dir, "nope.mp3").absolutePath, TagFormat.MP3, jpeg, 600)
        assertEquals(false, ok)
    }

    // ---------------- 样本构造 ----------------

    private fun id3File(): ByteArray {
        val body = byteArrayOf(3) + "晴天".encodeToByteArray()
        val size = body.size
        val frame = "TIT2".encodeToByteArray() + byteArrayOf(
            ((size shr 21) and 0x7F).toByte(),
            ((size shr 14) and 0x7F).toByte(),
            ((size shr 7) and 0x7F).toByte(),
            (size and 0x7F).toByte(),
            0, 0,
        ) + body
        val tagSize = frame.size
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0,
            ((tagSize shr 21) and 0x7F).toByte(),
            ((tagSize shr 14) and 0x7F).toByte(),
            ((tagSize shr 7) and 0x7F).toByte(),
            (tagSize and 0x7F).toByte(),
        )
        return header + frame + ByteArray(64) { 0x55 }
    }

    private fun flacFile(entries: List<String>): ByteArray {
        val vendor = "test".encodeToByteArray()
        var commentBody = leInt(vendor.size) + vendor + leInt(entries.size)
        entries.forEach { commentBody += leInt(it.encodeToByteArray().size) + it.encodeToByteArray() }
        val streamInfo = ByteArray(18).also {
            it[10] = 0x0A
            it[11] = 0x00
            it[12] = 0x00
        }
        val blocks = listOf(0 to streamInfo, 4 to commentBody)
        var out = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
        blocks.forEachIndexed { index, (type, body) ->
            val last = if (index == blocks.lastIndex) 0x80 else 0
            out += byteArrayOf(
                (last or type).toByte(),
                ((body.size shr 16) and 0xFF).toByte(),
                ((body.size shr 8) and 0xFF).toByte(),
                (body.size and 0xFF).toByte(),
            )
            out += body
        }
        return out + ByteArray(32) { 0x33 }
    }

    private fun leInt(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )
}
