package app.lxmusic.core.download

import app.lxmusic.core.metadata.DesktopAudioVerifier
import app.lxmusic.core.metadata.JaudiotaggerTagWriter
import app.lxmusic.core.metadata.TrackMetadata
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.platform.JvmCrypto
import app.lxmusic.core.source.LxEnv
import app.lxmusic.core.source.Candidate
import app.lxmusic.core.source.InMemorySourceStore
import app.lxmusic.core.source.SourceEntry
import app.lxmusic.core.source.SourceHost
import app.lxmusic.core.source.SourceRegistry
import app.lxmusic.core.source.SourceResolver
import app.lxmusic.core.source.UrlRequest
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 下载引擎端到端（本地 HTTP 服务 + 真实 MP3 样本）：
 * 音源脚本取址 → URL 校验 → 分段下载 → 结构校验 → 写标签 → 独立核验。
 */
class EngineEndToEndTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: HttpServer? = null

    @AfterTest
    fun tearDown() {
        scope.cancel()
        server?.stop(0)
    }

    private fun startServer(bytes: ByteArray): Int {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/a.mp3") { ex ->
            try {
                val range = ex.requestHeaders.getFirst("Range")
                val isHead = ex.requestMethod.equals("HEAD", ignoreCase = true)
                ex.responseHeaders.add("Content-Type", "audio/mpeg")
                ex.responseHeaders.add("Accept-Ranges", "bytes")

                if (range != null && range.startsWith("bytes=")) {
                    val spec = range.removePrefix("bytes=").trim()
                    val start = spec.substringBefore('-').toIntOrNull() ?: 0
                    val end = spec.substringAfter('-').toIntOrNull() ?: (bytes.size - 1)
                    val last = minOf(end, bytes.size - 1)
                    val len = (last - start + 1).coerceAtLeast(0)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$last/${bytes.size}")
                    ex.sendResponseHeaders(206, if (isHead) -1 else len.toLong())
                    if (!isHead) ex.responseBody.write(bytes, start, len)
                } else {
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    if (!isHead) ex.responseBody.write(bytes)
                }
            } catch (_: IOException) {
                // 客户端提前断开（HEAD/Range 探针）时忽略
            } finally {
                ex.close()
            }
        }
        s.executor = Executors.newCachedThreadPool()
        s.start()
        server = s
        return s.address.port
    }

    @Test
    fun downloadsTagsAndVerifiesFromScriptUrl() = runBlocking {
        val bytes = javaClass.getResourceAsStream("/sample.mp3")!!.use { it.readBytes() }
        val port = startServer(bytes)
        val outRoot = Files.createTempDirectory("lxmusic-e2e").toFile()

        val script = """
            lx.on(lx.EVENT_NAMES.request, function (payload) {
              return {
                source: payload.source,
                action: 'musicUrl',
                data: { url: 'http://127.0.0.1:$port/a.mp3', quality: payload.quality }
              }
            })
            lx.send(lx.EVENT_NAMES.inited, {
              status: true,
              sources: { wy: { name: 'e2e', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } }
            })
        """.trimIndent()

        val registry = SourceRegistry(InMemorySourceStore()) { entry ->
            SourceHost(
                id = entry.id,
                displayName = entry.name,
                env = LxEnv.DESKTOP,
                client = desktopHttpClient(),
                utils = JvmCrypto(),
                scope = scope,
            )
        }
        registry.import(SourceEntry(id = "e2e", name = "e2e", script = script))
        assertEquals(1, registry.readyHosts().size, "测试脚本应加载为 READY")

        val provider = object : SourceUrlProvider {
            override suspend fun fetch(candidate: Candidate, musicInfo: MusicInfo): FetchedUrl {
                val host = registry.host(candidate.sourceId) ?: error("host missing")
                val response = host.fetchMusicUrl(
                    UrlRequest(candidate.sourceKey, candidate.quality, musicInfo.raw, "music"),
                )
                val url = ((response["data"] as? JsonObject)?.get("url") as? JsonPrimitive)?.content
                    ?: error("缺少 data.url: $response")
                return FetchedUrl(url, candidate.quality)
            }
        }

        val engine = DownloadEngine(
            client = desktopHttpClient(),
            resolver = SourceResolver(registry),
            provider = provider,
            validator = AudioUrlValidator(desktopHttpClient()),
            refresher = UrlRefresher(),
            sinkFactory = DesktopSinkFactory(rootDir = { outRoot }, template = { "{artist}/{title}" }),
            tagWriter = JaudiotaggerTagWriter(),
            verifier = DesktopAudioVerifier(),
            store = InMemoryTaskStore(),
            clock = { System.currentTimeMillis() },
            chunkConcurrency = 4,
        )

        val job = DownloadJob(
            taskId = "t-e2e",
            musicInfo = MusicInfo(buildJsonObject { put("name", "晴天"); put("singer", "周杰伦"); put("songmid", "186016") }),
            songSource = "wy",
            targetQuality = Quality.EXHIGH,
            metadata = TrackMetadata(
                title = "晴天",
                artists = listOf("周杰伦"),
                album = "叶惠美",
                albumArtist = "周杰伦",
                quality = Quality.EXHIGH,
            ),
        )

        val outcome = engine.download(job)
        val file = File(outcome.handle.filePath)
        println("outcome: quality=${outcome.actualQuality} file=${file.absolutePath} size=${file.length()} verification=${outcome.verification}")
        assertTrue(file.exists(), "文件不存在")
        assertTrue(file.length() >= bytes.size.toLong(), "文件大小异常: ${file.length()} < ${bytes.size}")
        assertTrue(outcome.verification?.ok == true, "标签核验失败: ${outcome.verification}")
        registry.close()
    }
}
