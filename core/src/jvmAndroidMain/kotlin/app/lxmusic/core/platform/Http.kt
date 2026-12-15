package app.lxmusic.core.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import java.util.concurrent.TimeUnit

/**
 * 宿主 HTTP 客户端（桌面与 Android 共用 OkHttp 引擎）。
 * 音源脚本的 `lx.request`、URL 校验、音频下载都复用同一实例。
 *
 * 默认带浏览器 UA：部分音频 CDN（如网易云 m8.music.126.net）对默认 okhttp UA 会回 403。
 */
const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"

fun platformHttpClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    engine {
        config {
            followRedirects(true)
            connectTimeout(20, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
        }
    }
    defaultRequest {
        header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
        header(HttpHeaders.Accept, "*/*")
    }
}
