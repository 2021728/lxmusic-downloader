package app.lxmusic.core.source

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.net.UrlCheck
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 真实取址链路（需联网，默认跳过）。
 *
 * 运行：`gradle :core:jvmTest --tests "*LiveFetchTest" -Dlx.liveTest=true`
 * 需要 `-Dlx.scripts.dir=<脚本目录>`（默认用户 Downloads）。
 */
class LiveFetchTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun fetchesAndValidatesNetEaseUrl() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true 才跑联网用例")
            return@runBlocking
        }
        val dir = File(System.getProperty("lx.scripts.dir") ?: (System.getProperty("user.home") + "/Downloads"))
        val script = File(dir, "default.js")
        if (!script.isFile) {
            println("[skip] 未找到 ${script.absolutePath}")
            return@runBlocking
        }

        val client = desktopHttpClient()
        val host = SourceHost(
            id = "live",
            displayName = "live",
            env = LxEnv.DESKTOP,
            client = client,
            utils = JvmCrypto(),
            scope = scope,
            initTimeoutMillis = 20_000,
            logger = { println("    $it") },
        )
        try {
            host.load(script.readText())
            val info = host.info.value
            println("状态=${info.status} 声明源=${info.declaration?.sources?.keys}")
            assertTrue(info.status == SourceStatus.READY, info.statusDetail.orEmpty())

            val musicInfo: JsonObject = buildJsonObject {
                put("name", "晴天")
                put("singer", "周杰伦")
                put("albumName", "叶惠美")
                put("songmid", "186016")
                put("source", "wy")
                put("interval", "269")
            }

            val response = host.fetchMusicUrl(
                UrlRequest("wy", Quality.EXHIGH, musicInfo, type = "music"),
            )
            println("响应=$response")
            val data = response["data"] as? JsonObject
            val url = (data?.get("url") as? kotlinx.serialization.json.JsonPrimitive)?.content
            assertTrue(!url.isNullOrBlank(), "脚本未返回可用 URL: $response")

            val check = AudioUrlValidator(client).validate(url!!)
            println("URL 校验=$check")
            assertTrue(check is UrlCheck.Ok, "URL 不可用: $check")
            host.markSuccess(System.currentTimeMillis())
        } finally {
            host.close()
            runCatching { MusicInfo(musicInfoEmpty()) }
        }
    }

    private fun musicInfoEmpty() = buildJsonObject { put("name", "") }
}
