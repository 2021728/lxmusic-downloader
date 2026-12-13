package app.lxmusic.core.netease

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** 观察扫码轮询的真实返回码，默认跳过：`-Dlx.liveTest=true`。 */
class QrDebugTest {

    @Test
    fun observePollCodes() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true")
            return@runBlocking
        }
        val api = NeteaseApi(desktopHttpClient(), Weapi(JvmCrypto()))
        val session = api.qrCreate()
        println("unikey=${session.key}")
        repeat(6) { i ->
            delay(System.getProperty("lx.qrDelay", "3000").toLong())
            val result = api.qrPoll(session.key)
            println("poll#$i -> $result")
        }
    }
}
