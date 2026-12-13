package app.lxmusic.core.netease

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * 人工联调：生成二维码（PNG + SVG）并持续轮询，把每一步真实返回码打到日志。
 * 运行：`-Dlx.liveTest=true`，默认跳过。
 */
class QrSessionManualTest {

    @Test
    fun runSessionForHuman() = runBlocking {
        if (System.getProperty("lx.liveTest") != "true") {
            println("[skip] 需要 -Dlx.liveTest=true")
            return@runBlocking
        }
        val api = NeteaseApi(desktopHttpClient(), Weapi(JvmCrypto()))
        val session = api.qrCreate()
        val matrix = encodeQr(session.content, 45)
        println("unikey=${session.key}")
        println("content=${session.content}")

        val out = File("qr-login3.png")
        if (matrix != null) {
            val scale = 10
            val quiet = 4
            val size = (matrix.size + quiet * 2) * scale
            val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, size, size)
            g.color = java.awt.Color.BLACK
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix.isDark(x, y)) {
                        g.fillRect((x + quiet) * scale, (y + quiet) * scale, scale, scale)
                    }
                }
            }
            g.dispose()
            ImageIO.write(image, "png", out)
            println("png=${out.absolutePath}")

            val dim = matrix.size + quiet * 2
            val path = StringBuilder()
            for (y in 0 until matrix.size) {
                var x = 0
                while (x < matrix.size) {
                    if (!matrix.isDark(x, y)) {
                        x++
                        continue
                    }
                    var w = 1
                    while (x + w < matrix.size && matrix.isDark(x + w, y)) w++
                    path.append('M').append(x + quiet).append(' ').append(y + quiet)
                        .append('h').append(w).append('v').append(1).append("h-").append(w).append('z')
                    x += w
                }
            }
            val svg = File("qr-login3.svg")
            val sb = StringBuilder()
            sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ")
            sb.append(dim).append(' ').append(dim)
            sb.append("\" shape-rendering=\"crispEdges\"><rect width=\"").append(dim)
            sb.append("\" height=\"").append(dim).append("\" fill=\"#ffffff\"/><path d=\"")
            sb.append(path).append("\" fill=\"#000000\"/></svg>")
            svg.writeText(sb.toString())
            println("svg=${svg.absolutePath}")
        }

        repeat(80) { i ->
            delay(3_000)
            val result = api.qrPoll(session.key)
            println("poll#$i -> $result")
            if (result is QrPollResult.Authorized || result is QrPollResult.Expired) return@runBlocking
        }
    }
}
