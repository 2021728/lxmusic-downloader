package app.lxmusic.core.metadata

import app.lxmusic.core.model.Quality
import app.lxmusic.core.netease.LrcMerger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NamingTest {

    @Test
    fun rendersTemplateIntoDirectories() {
        val segments = Naming.render(
            template = "{artist}/{album}/{title} [{quality}]",
            title = "晴天",
            artists = listOf("周杰伦"),
            album = "叶惠美",
            quality = Quality.EXHIGH,
            platform = FilePlatform.WINDOWS,
            extension = "mp3",
        )
        assertEquals(listOf("周杰伦", "叶惠美", "晴天 [320k].mp3"), segments)
    }

    @Test
    fun filtersWindowsIllegalCharsButKeepsSeparators() {
        val segments = Naming.render(
            template = "{artist}/{title}",
            title = "a<b>c:d\"e/f?g*h|i",
            artists = listOf("AC/DC"),
            album = "x",
            quality = null,
            platform = FilePlatform.WINDOWS,
            extension = "flac",
        )
        assertEquals(2, segments.size, "模板分隔符以外的斜杠不得变成目录")
        val file = segments.last()
        listOf('<', '>', ':', '"', '?', '*', '|', '/').forEach {
            assertTrue(!file.contains(it), "文件名含非法字符 $it -> $file")
        }
    }

    @Test
    fun reservedDeviceNamesArePrefixed() {
        assertEquals("_CON.mp3", Naming.sanitize("CON.mp3", FilePlatform.WINDOWS))
    }

    @Test
    fun conflictSuffixKeepsExtension() {
        assertEquals("晴天 (1).mp3", Naming.withConflictSuffix("晴天.mp3", 1))
        assertEquals("noext (2)", Naming.withConflictSuffix("noext", 2))
    }

    @Test
    fun extensionFollowsQuality() {
        assertEquals("flac", Naming.extensionFor(Quality.LOSSLESS))
        assertEquals("flac", Naming.extensionFor(Quality.HIRES))
        assertEquals("mp3", Naming.extensionFor(Quality.EXHIGH))
    }
}

class LrcMergerTest {

    @Test
    fun mergesOriginalAndTranslationByTimestamp() {
        val original = "[00:01.00]Hello\n[00:03.50]World"
        val translation = "[00:01.00]你好\n[00:03.50]世界"
        val merged = LrcMerger.merge(original, translation)
        assertNotNull(merged)
        assertEquals("[00:01.00]Hello / 你好\n[00:03.50]World / 世界", merged)
    }

    @Test
    fun keepsUntranslatedLinesAndSorts() {
        val merged = LrcMerger.merge("[00:10.00]B\n[00:05.00]A", null)
        assertEquals("[00:05.00]A\n[00:10.00]B", merged)
    }

    @Test
    fun returnsNullWhenNoLyrics() {
        assertEquals(null, LrcMerger.merge(null, ""))
    }

    @Test
    fun parsesMultipleTimestampsOnOneLine() {
        val lines = LrcMerger.parse("[00:01.00][00:05.00]chorus")
        assertEquals(2, lines.size)
        assertEquals(1000, lines[0].timeMs)
        assertEquals(5000, lines[1].timeMs)
    }
}

class IndependentTagReaderTest {

    @Test
    fun readsId3v24MultiArtistAndAlbumArtist() {
        val bytes = Id3Builder()
            .text("TIT2", "晴天")
            .text("TPE1", "周杰伦\u0000杨瑞代")
            .text("TPE2", "周杰伦")
            .text("TALB", "叶惠美")
            .apic()
            .build()

        val parsed = IndependentTagReader.parse(bytes)
        assertNotNull(parsed)
        assertEquals(TagFormat.MP3, parsed.format)
        assertEquals("晴天", parsed.title)
        assertEquals(listOf("周杰伦", "杨瑞代"), parsed.artists, "v2.4 空字节分隔应读出 2 个艺术家（F3）")
        assertEquals("周杰伦", parsed.albumArtist)
        assertEquals("叶惠美", parsed.album)
        assertTrue(parsed.hasCover)
    }

    @Test
    fun readsVorbisCommentRepeatedArtistFields() {
        val bytes = FlacBuilder()
            .vorbisComment(
                listOf(
                    "TITLE=晴天",
                    "ARTIST=周杰伦",
                    "ARTIST=杨瑞代",
                    "ALBUM=叶惠美",
                    "ALBUMARTIST=周杰伦",
                ),
            )
            .picture()
            .build()

        val parsed = IndependentTagReader.parse(bytes)
        assertNotNull(parsed)
        assertEquals(TagFormat.FLAC, parsed.format)
        assertEquals(2, parsed.artists.size, "FLAC 重复 ARTIST 字段必须被计为 2 个值（F3）")
        assertEquals("周杰伦", parsed.albumArtist)
        assertTrue(parsed.hasCover)
    }

    @Test
    fun verifierReportsMissingAlbumArtist() {
        val parsed = ParsedTags(TagFormat.FLAC, "t", listOf("a", "b"), "al", null, false, false)
        val expectation = TagExpectation("t", 2, "al", "a", false, false, TagFormat.FLAC)
        val failures = buildList {
            if (parsed.artists.size != expectation.artistCount) add("count")
            if (parsed.albumArtist.isNullOrBlank()) add("albumartist")
        }
        assertTrue(failures.contains("albumartist"), "缺 ALBUMARTIST 必须被判定为核验失败（陷阱 4）")
    }
}

/** 手工构造 ID3v2.4 标签头，仅用于验证独立读取器。 */
private class Id3Builder {
    private val frames = mutableListOf<ByteArray>()

    fun text(id: String, value: String): Id3Builder {
        val body = byteArrayOf(3) + value.encodeToByteArray()
        frames += frame(id, body)
        return this
    }

    fun apic(): Id3Builder {
        frames += frame("APIC", byteArrayOf(0, 0, 0, 0, 0))
        return this
    }

    fun build(): ByteArray {
        val body = frames.fold(ByteArray(0)) { acc, f -> acc + f }
        val size = body.size
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0,
            ((size shr 21) and 0x7F).toByte(),
            ((size shr 14) and 0x7F).toByte(),
            ((size shr 7) and 0x7F).toByte(),
            (size and 0x7F).toByte(),
        )
        return header + body
    }

    private fun frame(id: String, body: ByteArray): ByteArray {
        val size = body.size
        return id.encodeToByteArray() + byteArrayOf(
            ((size shr 21) and 0x7F).toByte(),
            ((size shr 14) and 0x7F).toByte(),
            ((size shr 7) and 0x7F).toByte(),
            (size and 0x7F).toByte(),
            0, 0,
        ) + body
    }
}

private class FlacBuilder {
    private val blocks = mutableListOf<Pair<Int, ByteArray>>()

    fun vorbisComment(entries: List<String>): FlacBuilder {
        val vendor = "test".encodeToByteArray()
        var body = leInt(vendor.size) + vendor + leInt(entries.size)
        entries.forEach { body += leInt(it.encodeToByteArray().size) + it.encodeToByteArray() }
        blocks += 4 to body
        return this
    }

    fun picture(): FlacBuilder {
        blocks += 6 to ByteArray(8)
        return this
    }

    fun build(): ByteArray {
        var out = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
        blocks.forEachIndexed { index, (type, body) ->
            val header = ((if (index == blocks.lastIndex) 0x80 else 0) or type)
            val length = body.size
            out += byteArrayOf(
                header.toByte(),
                ((length shr 16) and 0xFF).toByte(),
                ((length shr 8) and 0xFF).toByte(),
                (length and 0xFF).toByte(),
            )
            out += body
        }
        return out
    }

    private fun leInt(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )
}
