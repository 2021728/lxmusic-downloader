package app.lxmusic.core.source

import app.lxmusic.core.model.Quality
import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 用真实社区脚本确认「应用登录 Cookie」确实被注入并被脚本读到：
 * default.js 在头部读到 `@wy_cookie` 后会打印「Cookie: 已配置」。
 *
 * 样本不入库，目录不存在时跳过。
 */
class CookieReachScriptTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun injectedCookieIsParsedByCommunityScript() = runBlocking {
        val dir = File(System.getProperty("lx.scripts.dir") ?: (System.getProperty("user.home") + "/Downloads"))
        val file = File(dir, "default.js")
        if (!file.isFile) {
            println("[skip] 未找到 ${file.absolutePath}")
            return@runBlocking
        }

        val logs = mutableListOf<String>()
        val host = SourceHost(
            id = "cookie-check",
            displayName = "cookie-check",
            env = LxEnv.DESKTOP,
            client = desktopHttpClient(),
            utils = JvmCrypto(),
            scope = scope,
            initTimeoutMillis = 20_000,
            logger = { logs += it },
            cookieProvider = { "MUSIC_U=0123456789abcdef0123456789abcdef; __csrf=testcsrf" },
        )
        try {
            host.load(file.readText())
            val hit = logs.any { it.contains("网易云音乐") && it.contains("Cookie: 已配置") }
            println("logs sample: " + logs.filter { it.contains("Cookie") }.take(3))
            assertTrue(hit, "脚本未读到注入的 @wy_cookie；日志：$logs")
        } finally {
            host.close()
        }
    }
}
