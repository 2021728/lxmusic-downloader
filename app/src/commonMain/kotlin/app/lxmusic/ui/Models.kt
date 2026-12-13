package app.lxmusic.ui

import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.Quality
import app.lxmusic.core.netease.NeteaseTrack
import app.lxmusic.core.netease.PlaylistSummary
import app.lxmusic.core.source.FallbackMode
import app.lxmusic.core.source.SourceStatus

/** 自适应断点（与 Material3 600/840dp 一致），由各平台入口计算后传入。 */
enum class AppWidthClass { COMPACT, MEDIUM, EXPANDED }

enum class Screen(val title: String) {
    QUEUE("下载队列"),
    SOURCES("音源管理"),
    NETEASE("网易云"),
    SETTINGS("设置"),
    ;

    companion object {
        val all = entries
    }
}

data class TaskUi(
    val id: String,
    val title: String,
    val artist: String,
    val state: DownloadState,
    val progress: Float,
    val downloadedText: String,
    val speedText: String?,
    val detail: String?,
    val fallbackBadge: String?,
    val targetQuality: Quality,
    val actualQuality: Quality?,
    val filePath: String?,
    val canPause: Boolean,
    val canRetry: Boolean,
    val canOpen: Boolean,
)

data class SourceUi(
    val id: String,
    val name: String,
    val version: String?,
    val author: String?,
    val declaredSources: String,
    val declaredQualities: String,
    val status: SourceStatus,
    val detail: String?,
    val enabled: Boolean,
    val lastSuccessText: String,
    val consecutiveFailures: Int,
)

@kotlinx.serialization.Serializable
data class SettingsUi(
    val defaultQuality: Quality = Quality.EXHIGH,
    val fallbackMode: FallbackMode = FallbackMode.QUALITY_FIRST,
    val songConcurrency: Int = 2,
    val chunkConcurrency: Int = 4,
    val downloadDir: String = "",
    val namingTemplate: String = "{artist}/{album}/{title} [{quality}]",
    val compatibilityMode: Boolean = false,
    val coverSize: Int = 600,
    /** 网易云登录 Cookie（MUSIC_U + __csrf），本地保存以便下次启动恢复登录态。 */
    val neteaseCookie: String? = null,
)

data class QrDialogUi(
    val matrix: app.lxmusic.core.netease.QrMatrix?,
    val status: String,
    val expired: Boolean = false,
)

data class AppUiState(
    val screen: Screen = Screen.QUEUE,
    val tasks: List<TaskUi> = emptyList(),
    val sources: List<SourceUi> = emptyList(),
    val neteaseLoggedIn: Boolean = false,
    val neteaseAccount: String? = null,
    val playlists: List<PlaylistSummary> = emptyList(),
    val selectedPlaylist: String? = null,
    val tracks: List<NeteaseTrack> = emptyList(),
    val settings: SettingsUi = SettingsUi(),
    val busy: Boolean = false,
    val message: String? = null,
    val compact: Boolean = false,
    val qr: QrDialogUi? = null,
)

interface AppActions {
    fun selectScreen(screen: Screen)
    fun importSource()
    fun toggleSource(id: String, enabled: Boolean)
    fun removeSource(id: String)
    fun reloadSources()

    fun setQuality(quality: Quality)
    fun setFallbackMode(mode: FallbackMode)
    fun setSongConcurrency(value: Int)
    fun setChunkConcurrency(value: Int)
    fun setNamingTemplate(value: String)
    fun setCompatibilityMode(value: Boolean)
    fun chooseDownloadDir()

    fun loginCookie(cookie: String)
    fun openQrLogin()
    fun refreshQr()
    fun closeQrLogin()
    fun openPlaylistByUrl(url: String)
    fun refreshPlaylists()
    fun openPlaylist(id: Long)
    fun enqueueSelectedPlaylist()
    fun enqueueTrack(track: NeteaseTrack)

    fun pauseTask(id: String)
    fun resumeTask(id: String)
    fun retryTask(id: String)
    fun openFile(id: String)
    fun openFolder(id: String)
    fun dismissMessage()
}
