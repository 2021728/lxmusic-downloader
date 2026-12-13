package app.lxmusic.core.netease

/**
 * 从各种网易云歌单链接里取出歌单 ID（D2 的「直接粘贴链接」入口）。
 *
 * 支持的形态：
 * - `https://music.163.com/#/playlist?id=123456`
 * - `https://music.163.com/playlist?id=123456&userid=1`
 * - `https://y.music.163.com/m/playlist?id=123456`
 * - `https://music.163.com/playlist/123456`
 * - 直接粘贴纯数字 ID
 *
 * 非歌单链接（如 `song?id=`）一律返回 null，避免把歌曲 ID 当歌单去请求。
 */
object PlaylistUrl {

    /** 只认参数名恰好是 id 的位置，`userid=` 之类不能误命中。 */
    private val ID_PARAM = Regex("""(?:[?&#;]|^)id=(\d+)""")
    private val PATH_ID = Regex("""/playlist/(\d+)""")
    private val PURE_ID = Regex("""^\d{3,20}$""")

    fun parse(input: String?): Long? {
        val text = input?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (PURE_ID.matches(text)) return text.toLongOrNull()

        // 必须明显是歌单链接，避免把 /song?id= 当成歌单
        if (!text.contains("playlist", ignoreCase = true)) return null

        ID_PARAM.find(text)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        return PATH_ID.find(text)?.groupValues?.get(1)?.toLongOrNull()
    }
}
