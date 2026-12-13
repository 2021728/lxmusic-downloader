package app.lxmusic.core.netease

/** 歌词合并：原文 + 翻译 → 单一合法 LRC（D5）。 */
object LrcMerger {

    data class Line(val timeMs: Long, val text: String)

    private val TAG_TIME = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")

    fun merge(original: String?, translation: String?): String? {
        val originalLines = parse(original)
        val translationLines = parse(translation)
        if (originalLines.isEmpty() && translationLines.isEmpty()) return null

        val byTime = linkedMapOf<Long, StringBuilder>()
        originalLines.forEach { line ->
            byTime.getOrPut(line.timeMs) { StringBuilder() }.append(line.text)
        }
        translationLines.forEach { line ->
            val sb = byTime.getOrPut(line.timeMs) { StringBuilder() }
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(line.text)
        }

        return buildString {
            byTime.entries.sortedBy { it.key }.forEach { (time, text) ->
                append('[').append(formatTime(time)).append(']').append(text).append('\n')
            }
        }.trimEnd()
    }

    fun parse(lrc: String?): List<Line> {
        if (lrc.isNullOrBlank()) return emptyList()
        val out = mutableListOf<Line>()
        for (raw in lrc.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val matches = TAG_TIME.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.substring(matches.last().range.last + 1).trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val frac = when (fracRaw.length) {
                    0 -> 0L
                    1 -> fracRaw.toLong() * 100
                    2 -> fracRaw.toLong() * 10
                    else -> fracRaw.take(3).toLong()
                }
                out += Line(min * 60_000 + sec * 1_000 + frac, text)
            }
        }
        return out
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val centis = (ms % 1000) / 10
        return buildString {
            if (minutes < 10) append('0')
            append(minutes).append(':')
            if (seconds < 10) append('0')
            append(seconds).append('.')
            if (centis < 10) append('0')
            append(centis)
        }
    }
}
