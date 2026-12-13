package app.lxmusic.core.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 封面帧注入的「写—读」闭环：注入后用独立解析器回读验证。 */
class CoverFrameWriterTest {

    private val jpeg = ByteArray(64) { (it + 1).toByte() }

    @Test
    fun injectsApicIntoExistingId3AndKeepsTextFrames() {
        val original = id3File(
            frames = listOf(
                textFrame("TIT2", "晴天"),
                textFrame("TPE1", "周杰伦\u0000杨瑞代"),
                textFrame("TPE2", "周杰伦"),
                textFrame("TALB", "叶惠美"),
            ),
            audioTail = ByteArray(32) { 0x55 },
        )

        val injected = CoverFrameWriter.inject(original, TagFormat.MP3, jpeg, 600, 600)
        assertNotNull(injected)

        val parsed = IndependentTagReader.parse(injected)
        assertNotNull(parsed)
        assertEquals("晴天", parsed.title, "注入封面不能破坏文本帧")
        assertEquals(2, parsed.artists.size, "多艺术家仍应为 2 个")
        assertTrue(parsed.hasCover, "APIC 帧应能被独立解析器读到（等效 E4）")
    }

    @Test
    fun replacesExistingApicInsteadOfDuplicating() {
        val once = CoverFrameWriter.inject(
            id3File(listOf(textFrame("TIT2", "A")), ByteArray(8)),
            TagFormat.MP3,
            jpeg,
            600,
            600,
        )!!
        val twice = CoverFrameWriter.inject(once, TagFormat.MP3, jpeg, 600, 600)!!

        assertEquals(1, countOccurrences(twice, "APIC".encodeToByteArray()), "重复注入不应堆叠 APIC 帧")
        assertTrue(IndependentTagReader.parse(twice)?.hasCover == true)
    }

    @Test
    fun createsId3TagWhenMissing() {
        val rawAudio = ByteArray(128) { 0x7F }
        val injected = CoverFrameWriter.inject(rawAudio, TagFormat.MP3, jpeg, 500, 500)
        assertNotNull(injected)
        val parsed = IndependentTagReader.parse(injected)
        assertNotNull(parsed, "无标签文件应被补出 ID3v2 标签")
        assertTrue(parsed.hasCover)
        // 音频数据必须原样保留在标签之后
        assertTrue(injected.takeLast(rawAudio.size).toByteArray().contentEquals(rawAudio))
    }

    @Test
    fun injectsFlacPictureBlockAndKeepsVorbisComment() {
        val original = flacFile(
            entries = listOf("TITLE=晴天", "ARTIST=周杰伦", "ARTIST=杨瑞代", "ALBUM=叶惠美", "ALBUMARTIST=周杰伦"),
            audioTail = ByteArray(16) { 0x33 },
        )

        val injected = CoverFrameWriter.inject(original, TagFormat.FLAC, jpeg, 600, 600)
        assertNotNull(injected)

        val parsed = IndependentTagReader.parse(injected)
        assertNotNull(parsed)
        assertEquals(TagFormat.FLAC, parsed.format)
        assertEquals(2, parsed.artists.size, "PICTURE 块不得破坏 VorbisComment")
        assertTrue(parsed.hasCover, "FLAC PICTURE 块应能被独立解析器读到")
    }

    @Test
    fun replacesExistingFlacPictureBlock() {
        val once = CoverFrameWriter.inject(flacFile(listOf("TITLE=A"), ByteArray(4)), TagFormat.FLAC, jpeg, 600, 600)!!
        val twice = CoverFrameWriter.inject(once, TagFormat.FLAC, jpeg, 600, 600)!!
        assertEquals(1, countPictureBlocks(twice), "重复注入不应产生多个 PICTURE 块")
    }

    @Test
    fun injectsIntoId3v23UsingPlainFrameSize() {
        // v2.3 的帧长度是普通大端 int32，不是 syncsafe——写错会让整段标签解析错位
        val original = id3File(
            frames = listOf(textFrameV23("TIT2", "晴天")),
            audioTail = ByteArray(8),
            major = 3,
        )
        val injected = CoverFrameWriter.inject(original, TagFormat.MP3, jpeg, 600, 600)
        assertNotNull(injected)

        val parsed = IndependentTagReader.parse(injected)
        assertNotNull(parsed)
        assertEquals("晴天", parsed.title, "v2.3 文本帧不应被错位的 APIC 破坏")
        assertTrue(parsed.hasCover, "v2.3 APIC 也必须能被独立解析器读出")
    }

    // ---------------- 构造样本 ----------------

    private fun textFrame(id: String, value: String): ByteArray {
        val body = byteArrayOf(3) + value.encodeToByteArray()
        return frame(id, body, syncSafe = true)
    }

    private fun textFrameV23(id: String, value: String): ByteArray {
        val body = byteArrayOf(3) + value.encodeToByteArray()
        return frame(id, body, syncSafe = false)
    }

    private fun frame(id: String, body: ByteArray, syncSafe: Boolean): ByteArray {
        val size = body.size
        val sizeBytes = if (syncSafe) {
            byteArrayOf(
                ((size shr 21) and 0x7F).toByte(),
                ((size shr 14) and 0x7F).toByte(),
                ((size shr 7) and 0x7F).toByte(),
                (size and 0x7F).toByte(),
            )
        } else {
            byteArrayOf(
                ((size shr 24) and 0xFF).toByte(),
                ((size shr 16) and 0xFF).toByte(),
                ((size shr 8) and 0xFF).toByte(),
                (size and 0xFF).toByte(),
            )
        }
        return id.encodeToByteArray() + sizeBytes + byteArrayOf(0, 0) + body
    }

    private fun id3File(frames: List<ByteArray>, audioTail: ByteArray, major: Int = 4): ByteArray {
        val body = frames.fold(ByteArray(0)) { acc, f -> acc + f }
        val size = body.size
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), major.toByte(), 0, 0,
            ((size shr 21) and 0x7F).toByte(),
            ((size shr 14) and 0x7F).toByte(),
            ((size shr 7) and 0x7F).toByte(),
            (size and 0x7F).toByte(),
        )
        return header + body + audioTail
    }

    private fun flacFile(entries: List<String>, audioTail: ByteArray): ByteArray {
        val vendor = "test".encodeToByteArray()
        var commentBody = leInt(vendor.size) + vendor + leInt(entries.size)
        entries.forEach { commentBody += leInt(it.encodeToByteArray().size) + it.encodeToByteArray() }
        // STREAMINFO（type 0，18 字节，采样率 44.1k）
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
        return out + audioTail
    }

    private fun countPictureBlocks(bytes: ByteArray): Int {
        var pos = 4
        var count = 0
        while (pos + 4 <= bytes.size) {
            val header = bytes[pos].toInt() and 0xFF
            val type = header and 0x7F
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            if (type == 6) count++
            pos += 4 + length
            if (header and 0x80 != 0) break
        }
        return count
    }

    private fun countOccurrences(haystack: ByteArray, needle: ByteArray): Int {
        var count = 0
        var i = 0
        while (i <= haystack.size - needle.size) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                count++
                i += needle.size
            } else {
                i++
            }
        }
        return count
    }

    private fun leInt(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )
}
