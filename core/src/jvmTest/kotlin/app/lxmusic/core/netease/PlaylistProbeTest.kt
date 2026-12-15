package app.lxmusic.core.netease

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** 联网探测歌单接口真实返回（`-Dlx.liveTest=true`）。 */
class PlaylistProbeTest {

    @Test
    fun probePlaylistDetail() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true")
            return@runBlocking
        }
        val api = NeteaseApi(desktopHttpClient(), Weapi(JvmCrypto()))
        runCatching { api.playlistDetail(3778678) }
            .onSuccess { tracks ->
                println("playlistDetail OK size=${tracks.size}")
                tracks.take(3).forEach { println("  track: id=${it.id} name=${it.name} artists=${it.artists} album=${it.album} durMs=${it.durationMs} cover=${it.coverUrl?.take(40)}") }
            }
            .onFailure { println("playlistDetail FAIL: ${it::class.simpleName}: ${it.message}") }
    }
}
