package app.lxmusic.core.source

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SourceHostTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hosts = mutableListOf<SourceHost>()

    @AfterTest
    fun tearDown() {
        hosts.forEach { it.close() }
        scope.cancel()
    }

    private fun host(id: String = "s1", initTimeout: Long = 3000): SourceHost {
        val host = SourceHost(
            id = id,
            displayName = id,
            env = LxEnv.DESKTOP,
            client = desktopHttpClient(),
            utils = JvmCrypto(),
            scope = scope,
            initTimeoutMillis = initTimeout,
        )
        hosts += host
        return host
    }

    private val musicInfo = MusicInfo(JsonObject(emptyMap()))

    @Test
    fun loadsScriptAndFetchesMusicUrl() = runBlocking {
        val script = """
            lx.on(lx.EVENT_NAMES.request, async function (info) {
              if (info.action !== 'musicUrl') {
                return { source: info.source, action: info.action, error: { code: 400, message: 'unsupported' } }
              }
              return { source: info.source, action: 'musicUrl', data: { url: 'https://cdn.example.com/a.mp3', quality: '320k' } }
            })
            lx.send(lx.EVENT_NAMES.inited, {
              sources: { wy: { name: '网易云', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k'] } },
              qualitys: ['128k', '320k'],
              actions: ['musicUrl']
            })
        """.trimIndent()

        val host = host()
        val declaration = host.load(script)
        assertEquals(SourceStatus.READY, host.info.value.status)
        assertTrue(declaration.sources.containsKey("wy"))
        assertEquals(listOf("128k", "320k"), declaration.sources.getValue("wy").qualities)

        val response = host.fetchMusicUrl(UrlRequest("wy", Quality.EXHIGH, musicInfo.raw, null))
        val data = response["data"] as? JsonObject
        assertNotNull(data)
        assertEquals("https://cdn.example.com/a.mp3", (data["url"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(Quality.EXHIGH, parseResponseQuality(response, Quality.STANDARD), "脚本回传 320k 应解析为 EXHIGH")
    }

    @Test
    fun rejectsRequestBeforeInited() = runBlocking {
        val script = """
            lx.on(lx.EVENT_NAMES.request, async function () {
              return { source: 'wy', action: 'musicUrl', data: { url: 'https://x/y.mp3' } }
            })
        """.trimIndent()

        val host = host(initTimeout = 500)
        host.load(script)
        assertEquals(SourceStatus.ERROR, host.info.value.status)

        val error = assertFailsWith<SourceException> {
            host.fetchMusicUrl(UrlRequest("wy", Quality.STANDARD, musicInfo.raw, null))
        }
        assertContains(error.message.orEmpty(), "gate", ignoreCase = true)
    }

    @Test
    fun brokenScriptDoesNotAffectOtherSources() = runBlocking {
        val broken = host(id = "broken")
        broken.load("this is not valid javascript {{{")
        assertEquals(SourceStatus.ERROR, broken.info.value.status)
        assertNotNull(broken.info.value.statusDetail)

        val healthy = host(id = "healthy")
        healthy.load(
            """
            lx.on(lx.EVENT_NAMES.request, async function (info) {
              return { source: info.source, action: 'musicUrl', data: { url: 'https://cdn.example.com/b.mp3' } }
            })
            lx.send(lx.EVENT_NAMES.inited, {
              sources: { wy: { name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } },
              qualitys: ['320k'], actions: ['musicUrl']
            })
            """.trimIndent(),
        )
        assertEquals(SourceStatus.READY, healthy.info.value.status, "单个脚本崩溃不得影响其他音源（B3）")
    }

    @Test
    fun toleratesNullInfoType() = runBlocking {
        val script = """
            lx.on(lx.EVENT_NAMES.request, async function (info) {
              if (info.info.type !== null) {
                return { source: info.source, action: 'musicUrl', error: { code: 500, message: 'type was not null' } }
              }
              return { source: info.source, action: 'musicUrl', data: { url: 'https://cdn.example.com/local.mp3' } }
            })
            lx.send(lx.EVENT_NAMES.inited, {
              sources: { local: { name: '本地', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } },
              qualitys: ['320k'], actions: ['musicUrl']
            })
        """.trimIndent()

        val host = host()
        host.load(script)
        val response = host.fetchMusicUrl(UrlRequest("local", Quality.EXHIGH, musicInfo.raw, type = null))
        assertTrue(response["error"] == null, "info.type == null 时宿主不应崩溃也不应报错（B4）")
    }

    @Test
    fun lxRequestErrorIsDeliveredAsCallbackError() = runBlocking {
        val script = """
            lx.on(lx.EVENT_NAMES.request, function (info) {
              return new Promise(function (resolve) {
                lx.request('http://127.0.0.1:1/never', { method: 'GET', timeout: 800 }, function (err) {
                  resolve({ source: info.source, action: 'musicUrl',
                            error: { code: 500, message: err ? 'request-error' : 'unexpected-success' } })
                })
              })
            })
            lx.send(lx.EVENT_NAMES.inited, {
              sources: { wy: { name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } },
              qualitys: ['320k'], actions: ['musicUrl']
            })
        """.trimIndent()

        val host = host()
        host.load(script)
        val response = host.fetchMusicUrl(UrlRequest("wy", Quality.EXHIGH, musicInfo.raw, null))
        val error = response["error"] as? JsonObject
        assertNotNull(error, "lx.request 失败必须以 err 回调返回，宿主不得挂起（B1）")
        assertContains((error["message"] as kotlinx.serialization.json.JsonPrimitive).content, "request-error")
    }
}
