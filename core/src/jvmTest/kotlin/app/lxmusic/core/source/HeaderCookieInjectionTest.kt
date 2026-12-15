package app.lxmusic.core.source

import app.lxmusic.core.download.desktopHttpClient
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 登录 Cookie 注入脚本头注解 + rawScript 暴露（下载可用性的前置条件）。 */
class HeaderCookieInjectionTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun injectsIntoExistingBanner() {
        val script = "/*!\n * @name 测试\n */\nconsole.log(1)"
        val out = injectHeaderCookie(script, "MUSIC_U=abc; __csrf=xyz")
        assertTrue(out.startsWith("/*!\n * @name 测试\n"), out)
        assertTrue(out.contains("@wy_cookie MUSIC_U=abc; __csrf=xyz"), out)
        // 注解必须在头部注释内部（第一个 */ 之前）
        assertTrue(out.indexOf("@wy_cookie") < out.indexOf("*/"), out)
        assertTrue(out.contains("console.log(1)"), "不能丢掉脚本正文")
    }

    @Test
    fun respectsScriptOwnCookie() {
        val script = "/*!\n * @wy_cookie MUSIC_U=user-owned\n */\nconsole.log(1)"
        val out = injectHeaderCookie(script, "MUSIC_U=app")
        assertEquals(script, out, "脚本已显式配置非空 @wy_cookie 时不应覆盖")
    }

    @Test
    fun replacesEmptyOrNullCookieAnnotation() {
        val script = "/*!\n * @wy_cookie null\n */\nconsole.log(1)"
        val out = injectHeaderCookie(script, "MUSIC_U=app")
        assertTrue(out.contains("@wy_cookie MUSIC_U=app"), out)
        assertTrue(!out.contains("@wy_cookie null"), out)
    }

    @Test
    fun prependsBannerWhenMissing() {
        val script = "console.log(1)"
        val out = injectHeaderCookie(script, "MUSIC_U=app")
        assertTrue(out.startsWith("/*!\n * @wy_cookie MUSIC_U=app\n */\n"), out)
        assertTrue(out.endsWith("console.log(1)"))
    }

    @Test
    fun movesLeadingWhitespaceSoBannerIsAnchored() {
        val script = "\n\n/*!\n * @name x\n */\nbody"
        val out = injectHeaderCookie(script, "MUSIC_U=app")
        assertTrue(out.startsWith("/*!"), "头部正则锚定 ^\\/\\*!，/ 必须位于字符串开头: $out")
        assertTrue(out.contains("@wy_cookie MUSIC_U=app"), out)
    }

    @Test
    fun noCookieMeansUntouched() {
        val script = "/*!\n * @name x\n */\nbody"
        assertEquals(script, injectHeaderCookie(script, null))
        assertEquals(script, injectHeaderCookie(script, "   "))
    }

    @Test
    fun rawScriptIsExposedToScriptAndCarriesInjectedCookie() = runBlocking {
        val script = """
            /*!
             * @name rawcheck
             */
            const info = globalThis.lx.currentScriptInfo
            const has = typeof info.rawScript === 'string' && info.rawScript.indexOf('@wy_cookie') >= 0
            lx.on(lx.EVENT_NAMES.request, function () {})
            lx.send(lx.EVENT_NAMES.inited, {
              status: true,
              sources: { wy: { name: has ? 'cookie-ok' : 'cookie-miss', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } }
            })
        """.trimIndent()

        val host = SourceHost(
            id = "rawcheck",
            displayName = "rawcheck",
            env = LxEnv.DESKTOP,
            client = desktopHttpClient(),
            utils = JvmCrypto(),
            scope = scope,
            cookieProvider = { "MUSIC_U=abc; __csrf=xyz" },
        )
        try {
            val decl = host.load(script)
            assertEquals(SourceStatus.READY, host.info.value.status, host.info.value.statusDetail.orEmpty())
            assertEquals("cookie-ok", decl.sources["wy"]?.name)
            // 另确认 host 能接受更多音质档位而不抛
            val qualities: List<String> = decl.sources["wy"]?.qualities ?: emptyList()
            assertTrue(qualities.contains("128k"))
        } finally {
            host.close()
        }
    }
}
