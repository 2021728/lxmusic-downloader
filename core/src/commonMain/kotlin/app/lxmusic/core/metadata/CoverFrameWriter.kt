package app.lxmusic.core.metadata

/**
 * 封面帧注入器：不依赖 `javax.imageio`，直接操作容器字节。
 *
 * 存在原因：Jaudiotagger 的 `ArtworkFactory` 依赖 `javax.imageio`（Dalvik 上不存在），
 * 因此 Android 端文本字段照常用 Jaudiotagger 写，封面则由本类插入
 * ID3v2 `APIC` 帧 / FLAC `PICTURE` 元数据块。
 *
 * 写入结果可被 [IndependentTagReader] 直接回读，形成「写—读」闭环验证。
 */
object CoverFrameWriter {

    /**
     * 把 JPEG 封面写入容器。
     * @return 注入后的完整文件字节；格式不支持时返回 null。
     */
    fun inject(
        bytes: ByteArray,
        format: TagFormat,
        jpeg: ByteArray,
        width: Int,
        height: Int,
    ): ByteArray? = when (format) {
        TagFormat.MP3 -> injectId3(bytes, jpeg, width, height)
        TagFormat.FLAC -> injectFlacPicture(bytes, flacPictureBlock(jpeg, width, height))
        TagFormat.UNKNOWN -> null
    }

    // ---------------- ID3v2 (MP3) ----------------

    private const val APIC_ID = "APIC"
    private const val ID3_HEADER = 10

    private fun injectId3(bytes: ByteArray, jpeg: ByteArray, width: Int, height: Int): ByteArray? {
        if (bytes.size < ID3_HEADER || !startsWithId3(bytes)) {
            // 没有 ID3 标签：新建一个只含封面的 v2.4 标签
            val apic = apicFrame(jpeg, width, height, syncSafeSize = true)
            return id3Header(4, apic.size) + apic + bytes
        }

        val major = bytes[3].toInt()
        if (major !in 3..4) return null
        val flags = bytes[5].toInt() and 0xFF
        val tagSize = syncSafe(bytes, 6)
        val tagEnd = (ID3_HEADER + tagSize).coerceAtMost(bytes.size)
        val audio = bytes.copyOfRange(tagEnd, bytes.size)
        val newApic = apicFrame(jpeg, width, height, syncSafeSize = major >= 4)

        var pos = ID3_HEADER
        // 跳过扩展头（0x40）
        if (flags and 0x40 != 0 && pos + 4 <= tagEnd) {
            pos += if (major >= 4) syncSafe(bytes, pos) else beInt(bytes, pos) + 4
        }

        val kept = mutableListOf<ByteArray>()
        while (pos + 10 <= tagEnd) {
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            val size = if (major >= 4) syncSafe(bytes, pos + 4) else beInt(bytes, pos + 4)
            if (size <= 0 || pos + 10 + size > tagEnd) break
            val frame = bytes.copyOfRange(pos, pos + 10 + size)
            if (id != APIC_ID) kept += frame
            pos += 10 + size
        }

        val body = kept.fold(newApic) { acc, frame -> acc + frame }
        val headerFlags = flags and 0x40.inv() and 0xFF // 丢弃扩展头标记
        return id3Header(major, body.size, headerFlags) + body + audio
    }

    private fun startsWithId3(bytes: ByteArray): Boolean =
        bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()

    private fun id3Header(major: Int, bodySize: Int, flags: Int = 0): ByteArray {
        val size = listOf(21, 14, 7, 0).map { ((bodySize shr it) and 0x7F).toByte() }
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), major.toByte(), 0, flags.toByte()) +
            size.toByteArray()
    }

    /** APIC：encoding(1)=ISO-8859-1 | mime\0 | pictureType=3 | description\0 | 图像数据。 */
    private fun apicFrame(jpeg: ByteArray, width: Int, height: Int, syncSafeSize: Boolean): ByteArray {
        require(width > 0 && height > 0)
        val mime = "image/jpeg".encodeToByteArray()
        val body = byteArrayOf(0) + mime + byteArrayOf(0) + byteArrayOf(3) + byteArrayOf(0) + jpeg
        // v2.4 帧长度是 syncsafe；v2.3 是普通大端 int32
        val size = if (syncSafeSize) {
            listOf(21, 14, 7, 0).map { ((body.size shr it) and 0x7F).toByte() }
        } else {
            beInt32(body.size).map { it }
        }
        return APIC_ID.encodeToByteArray() + size.toByteArray() + byteArrayOf(0, 0) + body
    }

    private fun syncSafe(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0x7F) shl 21) or ((bytes[at + 1].toInt() and 0x7F) shl 14) or
            ((bytes[at + 2].toInt() and 0x7F) shl 7) or (bytes[at + 3].toInt() and 0x7F)

    private fun beInt(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

    // ---------------- FLAC (VorbisComment 容器元数据块) ----------------

    private const val PICTURE_BLOCK = 6

    private fun injectFlacPicture(bytes: ByteArray, pictureBlock: ByteArray): ByteArray? {
        if (bytes.size < 4 || !startsWithFlac(bytes)) return null

        val blocks = mutableListOf<Pair<Int, ByteArray>>()
        var pos = 4
        while (pos + 4 <= bytes.size) {
            val header = bytes[pos].toInt() and 0xFF
            val type = header and 0x7F
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            if (pos + 4 + length > bytes.size) return null
            if (type != PICTURE_BLOCK) {
                blocks += type to bytes.copyOfRange(pos + 4, pos + 4 + length)
            }
            val isLast = header and 0x80 != 0
            pos += 4 + length
            if (isLast) break
        }

        blocks += PICTURE_BLOCK to pictureBlock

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
        return out + bytes.copyOfRange(pos, bytes.size)
    }

    private fun startsWithFlac(bytes: ByteArray): Boolean =
        bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()

    /** PICTURE 块：type=3 | mimeLen+mime | descLen | w | h | depth | colors | dataLen | data。 */
    private fun flacPictureBlock(jpeg: ByteArray, width: Int, height: Int): ByteArray {
        val mime = "image/jpeg".encodeToByteArray()
        return beInt32(3) +
            beInt32(mime.size) + mime +
            beInt32(0) +
            beInt32(width) + beInt32(height) + beInt32(24) + beInt32(0) +
            beInt32(jpeg.size) + jpeg
    }

    private fun beInt32(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )
}
