package app.lxmusic.core.model

/**
 * 音质档位。三套命名（UI 标签 / 网易云 level / 洛雪 quality）的单一映射源。
 *
 * 陷阱（大纲 2.1.4）：只有 LOSSLESS / HIRES 允许携带 FLAC 编码参数，
 * 其余档位强制 flac 会被服务端拒绝。见 [isFlacEncoded]。
 */
enum class Quality(
    val level: String,
    val lxName: String,
    val label: String,
) {
    STANDARD("standard", "128k", "标准"),
    HIGHER("higher", "192k", "较高"),
    EXHIGH("exhigh", "320k", "极高"),
    LOSSLESS("lossless", "flac", "无损"),
    HIRES("hires", "flac24bit", "Hi-Res"),
    ;

    /** 与枚举顺序一致的档位高低，用于回退链降级判断。 */
    val rank: Int get() = ordinal

    /** 仅无损两档携带 encodeType=flac。 */
    val isFlacEncoded: Boolean get() = this == LOSSLESS || this == HIRES

    fun lower(): Quality? = entries.getOrNull(ordinal - 1)

    companion object {
        fun fromLx(name: String?): Quality? {
            if (name == null) return null
            entries.firstOrNull { it.lxName.equals(name, ignoreCase = true) }?.let { return it }
            return when (name.trim().lowercase()) {
                "128k", "128kbps" -> STANDARD
                "192k", "192kbps" -> HIGHER
                "320k", "320kbps" -> EXHIGH
                "flac" -> LOSSLESS
                "flac24bit", "flac32bit", "hires", "hi-res" -> HIRES
                else -> null
            }
        }

        fun fromLevel(level: String?): Quality? =
            entries.firstOrNull { it.level.equals(level, ignoreCase = true) }
    }
}
