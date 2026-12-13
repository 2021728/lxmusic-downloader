package app.lxmusic.core.metadata

/**
 * 独立标签读取器：手写 ID3v2.3/2.4 与 FLAC VorbisComment 解析。
 *
 * 存在的唯一目的就是「不用写入库回读自证」（陷阱 2 / A4）。
 * 桌面端若存在 ffprobe 可另作基线，但本解析器是默认证据来源。
 */
object IndependentTagReader {

    fun parse(bytes: ByteArray): ParsedTags? = when {
        bytes.size >= 10 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte() ->
            parseId3(bytes)

        bytes.size >= 8 && bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte() -> parseFlac(bytes)

        else -> null
    }

    /** 结构可播放性：MP3 有帧同步、FLAC 有 STREAMINFO 且采样率 > 0。 */
    fun structurallyPlayable(bytes: ByteArray): Boolean = when {
        bytes.size >= 10 && bytes[0] == 'I'.code.toByte() -> hasMp3FrameSync(bytes, id3Size(bytes) + 10)
        bytes.size >= 8 && bytes[0] == 'f'.code.toByte() -> flacSampleRate(bytes) > 0
        else -> false
    }

    // ---------------- ID3 ----------------

    private fun id3Size(b: ByteArray): Int =
        ((b[6].toInt() and 0x7F) shl 21) or ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or (b[9].toInt() and 0x7F)

    private fun parseId3(b: ByteArray): ParsedTags? {
        if (b.size < 10) return null
        val major = b[3].toInt()
        val tagSize = id3Size(b)
        val end = (10 + tagSize).coerceAtMost(b.size)
        val flags = b[5].toInt()
        var pos = 10

        // 跳过扩展头
        if (flags and 0x40 != 0 && pos + 4 <= end) {
            pos += if (major >= 4) syncsafe(b, pos) else beInt(b, pos) + 4
        }

        var title: String? = null
        var artists: List<String> = emptyList()
        var album: String? = null
        var albumArtist: String? = null
        var hasCover = false
        var hasLyrics = false

        while (pos + 10 <= end) {
            val id = String(b, pos, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val size = if (major >= 4) syncsafe(b, pos + 4) else beInt(b, pos + 4)
            if (size <= 0 || pos + 10 + size > end + 1) break
            val dataStart = pos + 10
            val data = b.copyOfRange(dataStart, (dataStart + size).coerceAtMost(b.size))
            when (id) {
                "TIT2" -> title = decodeText(data)
                "TALB" -> album = decodeText(data)
                "TPE1" -> artists = splitArtists(decodeText(data).orEmpty(), major)
                "TPE2" -> albumArtist = decodeText(data)
                "APIC" -> hasCover = true
                "USLT", "SYLT" -> hasLyrics = true
            }
            pos += 10 + size
        }

        return ParsedTags(
            format = TagFormat.MP3,
            title = title,
            artists = artists.filter { it.isNotBlank() },
            album = album,
            albumArtist = albumArtist,
            hasCover = hasCover,
            hasLyrics = hasLyrics,
        )
    }

    /** v2.4 用空字节分隔多值；v2.3 无原生多值，兼容模式写 `; `。 */
    private fun splitArtists(raw: String, major: Int): List<String> {
        if (raw.isBlank()) return emptyList()
        val parts = when {
            raw.contains('\u0000') -> raw.split('\u0000')
            raw.contains("; ") -> raw.split("; ")
            major < 4 && raw.contains('/') && !raw.contains("AC/DC") -> raw.split('/')
            else -> listOf(raw)
        }
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun syncsafe(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0x7F) shl 21) or ((b[at + 1].toInt() and 0x7F) shl 14) or
            ((b[at + 2].toInt() and 0x7F) shl 7) or (b[at + 3].toInt() and 0x7F)

    private fun beInt(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    private fun decodeText(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val encoding = data[0].toInt() and 0xFF
        val body = data.copyOfRange(1, data.size)
        val text = when (encoding) {
            0 -> String(body, Charsets.ISO_8859_1)
            1 -> decodeUtf16(body, withBom = true)
            2 -> decodeUtf16(body, withBom = false)
            else -> body.decodeToString()
        }
        return text.trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeUtf16(bytes: ByteArray, withBom: Boolean): String {
        var offset = 0
        var littleEndian = true
        if (withBom && bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                littleEndian = true
                offset = 2
            } else if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                littleEndian = false
                offset = 2
            }
        }
        val sb = StringBuilder()
        var i = offset
        while (i + 1 < bytes.size) {
            val code = if (littleEndian) {
                (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
            } else {
                ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            }
            sb.append(code.toChar())
            i += 2
        }
        return sb.toString()
    }

    private fun hasMp3FrameSync(b: ByteArray, from: Int): Boolean {
        var i = from.coerceAtLeast(0)
        while (i + 1 < b.size) {
            if ((b[i].toInt() and 0xFF) == 0xFF && (b[i + 1].toInt() and 0xE0) == 0xE0) return true
            i++
        }
        return false
    }

    // ---------------- FLAC ----------------

    private fun parseFlac(b: ByteArray): ParsedTags? {
        var pos = 4
        var artists: List<String> = emptyList()
        var album: String? = null
        var albumArtist: String? = null
        var title: String? = null
        var hasCover = false
        var hasLyrics = false

        while (pos + 4 <= b.size) {
            val header = b[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val type = header and 0x7F
            val length = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            val start = pos + 4
            val end = (start + length).coerceAtMost(b.size)

            when (type) {
                4 -> parseVorbisComment(b, start, end)?.let { fields ->
                    val collected = mutableListOf<String>()
                    fields.forEach { (key, value) ->
                        when (key) {
                            "TITLE" -> title = value
                            "ALBUM" -> album = value
                            "ALBUMARTIST", "ALBUM ARTIST" -> albumArtist = value
                            "ARTIST" -> collected += value
                            "LYRICS", "UNSYNCEDLYRICS" -> hasLyrics = true
                        }
                    }
                    if (collected.isNotEmpty()) artists = collected
                }

                6 -> hasCover = true
            }

            if (isLast) break
            pos = end
        }

        return ParsedTags(
            format = TagFormat.FLAC,
            title = title,
            artists = artists,
            album = album,
            albumArtist = albumArtist,
            hasCover = hasCover,
            hasLyrics = hasLyrics,
        )
    }

    private fun parseVorbisComment(b: ByteArray, start: Int, end: Int): List<Pair<String, String>>? {
        var pos = start
        if (pos + 4 > end) return null
        val vendorLen = leInt(b, pos); pos += 4 + vendorLen
        if (pos + 4 > end) return null
        val count = leInt(b, pos); pos += 4
        val out = mutableListOf<Pair<String, String>>()
        var guard = 0
        while (guard < count && pos + 4 <= end) {
            val len = leInt(b, pos); pos += 4
            if (len <= 0 || pos + len > end) break
            val entry = b.copyOfRange(pos, pos + len).decodeToString()
            pos += len
            val eq = entry.indexOf('=')
            if (eq > 0) out += entry.substring(0, eq).uppercase() to entry.substring(eq + 1)
            guard++
        }
        return out
    }

    private fun leInt(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun flacSampleRate(b: ByteArray): Int {
        var pos = 4
        while (pos + 4 <= b.size) {
            val header = b[pos].toInt() and 0xFF
            val type = header and 0x7F
            val length = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            if (type == 0 && length >= 18 && pos + 4 + 17 <= b.size) {
                val s = pos + 4 + 10
                return ((b[s].toInt() and 0xFF) shl 12) or ((b[s + 1].toInt() and 0xFF) shl 4) or
                    ((b[s + 2].toInt() and 0xF0) shr 4)
            }
            if (header and 0x80 != 0) break
            pos += 4 + length
        }
        return 0
    }
}
