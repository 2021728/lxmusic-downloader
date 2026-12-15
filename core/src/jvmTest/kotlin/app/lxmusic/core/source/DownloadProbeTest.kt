package app.lxmusic.core.source

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.net.UrlCheck
import app.lxmusic.core.netease.NeteaseApi
import app.lxmusic.core.netease.Weapi
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.Test

/** 联网探测真实取址：哪条路径能拿到 URL（`-Dlx.liveTest=true`）。 */
class DownloadProbeTest {

    @Test
    fun probeFetchUrl() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip]")
            return@runBlocking
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val client = desktopHttpClient()
            val api = NeteaseApi(client, Weapi(JvmCrypto()))
            val tracks = api.playlistDetail(3778678).take(3)
            val dir = File(System.getProperty("user.home"), "Downloads")

            val scripts = listOf(
                "default.js",
                "Xinglan.aggregate.sound.sourcesv3.1.2.js",
                "stellarwave-v4.0.1.js",
            )

            for (name in scripts) {
                val file = File(dir, name)
                if (!file.isFile) { println("SKIP missing $name"); continue }
                val host = SourceHost(
                    id = name, displayName = name.removeSuffix(".js"), env = LxEnv.MOBILE,
                    client = client, utils = JvmCrypto(), scope = scope,
                    initTimeoutMillis = 20_000, logger = { },
                )
                host.load(file.readText())
                if (host.info.value.status != SourceStatus.READY) {
                    println("[$name] NOT READY: ${host.info.value.statusDetail}")
                    host.close(); continue
                }
                println("[$name] READY")
                for (track in tracks) {
                    val info: JsonObject = track.toMusicInfo().raw
                    for (q in listOf(Quality.STANDARD, Quality.EXHIGH)) {
                        val r = runCatching { host.fetchMusicUrl(UrlRequest("wy", q, info, "music")) }
                        val url = ((r.getOrNull()?.get("data") as? JsonObject)?.get("url") as? JsonPrimitive)?.content
                        if (!url.isNullOrBlank()) {
                            val check = runCatching { AudioUrlValidator(client).validate(url) }.getOrNull()
                            println("  OK  ${track.name} @${q.lxName}: ${url.take(70)}… -> $check")
                        } else {
                            val msg = r.exceptionOrNull()?.message
                                ?: (r.getOrNull()?.get("error") as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.content }?.take(160)
                            println("  --  ${track.name} @${q.lxName}: ${msg ?: r.getOrNull()}")
                        }
                    }
                }
                host.close()
            }
        } finally {
            scope.cancel()
        }
    }
}
