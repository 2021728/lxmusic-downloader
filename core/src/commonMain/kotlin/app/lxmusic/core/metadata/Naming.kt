package app.lxmusic.core.metadata

import app.lxmusic.core.model.Quality

enum class FilePlatform { WINDOWS, POSIX }

/** 文件命名模板（大纲 2.6.3）：`{artist}/{album}/{title} [{quality}]`。 */
object Naming {

    private val WINDOWS_ILLEGAL = charArrayOf('<', '>', ':', '"', '/', '\\', '|', '?', '*')
    private val RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /**
     * 渲染模板并做目录拆分。`/` 在模板中是目录分隔符，不参与非法字符过滤。
     */
    fun render(
        template: String,
        title: String,
        artists: List<String>,
        album: String,
        quality: Quality?,
        platform: FilePlatform,
        extension: String,
    ): List<String> {
        val artistText = artists.joinToString(", ").ifBlank { "未知艺术家" }
        fun value(raw: String): String = sanitize(raw.replace('/', '_'), platform)

        val rendered = template
            .replace("{artist}", value(artistText))
            .replace("{album}", value(album.ifBlank { "未知专辑" }))
            .replace("{title}", value(title.ifBlank { "未知歌曲" }))
            .replace("{quality}", quality?.lxName ?: "")
            .replace("{level}", quality?.level ?: "")

        val segments = rendered.split('/')
            .map { sanitize(it, platform) }
            .filter { it.isNotBlank() }
            .toMutableList()
        if (segments.isEmpty()) segments += "未知歌曲"
        segments[segments.lastIndex] = segments.last() + "." + extension
        return segments
    }

    fun sanitize(raw: String, platform: FilePlatform): String {
        var name = raw
        if (platform == FilePlatform.WINDOWS) {
            for (c in WINDOWS_ILLEGAL) name = name.replace(c, '_')
            name = name.trimEnd('.', ' ')
            val stem = name.substringBefore('.')
            if (RESERVED.contains(stem.uppercase())) name = "_$name"
        } else {
            name = name.replace('/', '_')
        }
        if (name.length > 120) name = name.take(120)
        return name
    }

    /** 同名冲突后缀：(1) (2) ……（G4）。 */
    fun withConflictSuffix(name: String, index: Int): String {
        if (index <= 0) return name
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name ($index)" else name.substring(0, dot) + " ($index)" + name.substring(dot)
    }

    fun extensionFor(quality: Quality): String = if (quality.isFlacEncoded) "flac" else "mp3"
}
