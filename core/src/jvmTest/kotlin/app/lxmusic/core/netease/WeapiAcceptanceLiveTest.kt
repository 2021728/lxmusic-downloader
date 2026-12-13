package app.lxmusic.core.netease

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 验证 WEAPI 加密被服务端接受（需联网，默认跳过）。
 *
 * 判据：未登录调用账号接口时，服务端返回 200 + 空账号（不会抛异常），
 * 或返回带业务 code 的错误；只要不是 -460（Cheating）或「响应不是 JSON」即通过。
 */
class WeapiAcceptanceLiveTest {

    @Test
    fun serverAcceptsOurEncryption() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true")
            return@runBlocking
        }
        val api = NeteaseApi(desktopHttpClient(), Weapi(JvmCrypto()))
        val result = runCatching { api.account() }
        println("account() -> " + (result.getOrNull() ?: result.exceptionOrNull()?.message))
        val message = result.exceptionOrNull()?.message.orEmpty()

        val accepted = (result.isSuccess && result.getOrNull() == null) ||
            (message.contains("code=") && !message.contains("-460"))
        assertTrue(accepted, "WEAPI 未被接受：" + message)
        assertTrue(!message.contains("-460"), "服务端判定 Cheating（加密错误）：" + message)
        assertTrue(!message.contains("响应不是 JSON"), "响应不是 JSON：" + message)
    }
}
