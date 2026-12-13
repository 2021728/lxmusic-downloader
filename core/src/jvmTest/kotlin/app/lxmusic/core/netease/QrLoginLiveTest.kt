package app.lxmusic.core.netease

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 二维码登录链路（需联网，默认跳过）：`-Dlx.liveTest=true`。
 * 只验证「申请 unikey → 本地生成二维码 → 轮询返回待扫码」，不完成真实登录。
 */
class QrLoginLiveTest {

    @Test
    fun createsQrAndPollsWaiting() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true")
            return@runBlocking
        }
        val api = NeteaseApi(desktopHttpClient(), Weapi(JvmCrypto()))
        val session = api.qrCreate()
        println("unikey=${session.key.take(8)}… content=${session.content}")
        assertTrue(session.key.isNotBlank(), "未拿到 unikey")

        val matrix = encodeQr(session.content, 45)
        assertNotNull(matrix, "二维码矩阵生成失败")
        val dark = matrix.cells.count { it }
        println("matrix=${matrix.size}x${matrix.size} dark=$dark")
        assertTrue(dark > 0)

        val poll = api.qrPoll(session.key)
        println("poll=$poll")
        assertTrue(
            poll is QrPollResult.Waiting || poll is QrPollResult.Scanned || poll is QrPollResult.Expired,
            "首次轮询应返回待扫码/已扫码/过期，实际 $poll",
        )
    }
}
