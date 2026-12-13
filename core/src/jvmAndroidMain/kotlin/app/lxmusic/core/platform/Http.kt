package app.lxmusic.core.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.TimeUnit

/**
 * 宿主 HTTP 客户端（桌面与 Android 共用 OkHttp 引擎）。
 * 音源脚本的 `lx.request`、URL 校验、音频下载都复用同一实例。
 */
fun platformHttpClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    engine {
        config {
            followRedirects(true)
            connectTimeout(20, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
        }
    }
}
