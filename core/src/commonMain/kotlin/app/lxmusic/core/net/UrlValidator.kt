package app.lxmusic.core.net

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareHead
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import kotlinx.coroutines.withTimeout

/** URL 可用性验证结果（大纲 2.1.3 硬规则）。 */
sealed interface UrlCheck {
    data class Ok(
        val status: Int,
        val contentLength: Long?,
        val acceptsRanges: Boolean,
        val contentType: String?,
    ) : UrlCheck

    data class Fail(val reason: String, val status: Int? = null) : UrlCheck
}

/**
 * 音源返回的 URL 必须验证后才可交给下载器：
 * HEAD 或 `Range: bytes=0-0` 小请求，状态码 200/206 且 Content-Type 以 audio 或 video 开头。
 */
class AudioUrlValidator(
    private val client: HttpClient,
    private val allowedPrefixes: List<String> = listOf("audio/", "video/"),
    private val timeoutMillis: Long = 12_000L,
) {

    suspend fun validate(url: String): UrlCheck {
        val head = runCatching { head(url) }.getOrNull()
        if (head is UrlCheck.Ok) return head
        val ranged = runCatching { rangeProbe(url) }.getOrNull()
        if (ranged is UrlCheck.Ok) return ranged
        if (head is UrlCheck.Fail && head.status == 403) return head
        return ranged ?: head ?: UrlCheck.Fail("无法连接")
    }

    private suspend fun head(url: String): UrlCheck = withTimeout(timeoutMillis) {
        client.prepareHead(url).execute { response ->
            val status = response.status.value
            val ct = response.headers["Content-Type"]
            val len = response.headers["Content-Length"]?.toLongOrNull()
            val ranges = response.headers["Accept-Ranges"]?.contains("bytes", ignoreCase = true) == true
            when {
                status !in listOf(200, 206) -> UrlCheck.Fail("HEAD 状态码 $status", status)
                ct == null || allowedPrefixes.none { ct.startsWith(it, ignoreCase = true) } ->
                    UrlCheck.Fail("Content-Type 非音频: $ct", status)

                else -> UrlCheck.Ok(status, len, ranges, ct)
            }
        }
    }

    private suspend fun rangeProbe(url: String): UrlCheck = withTimeout(timeoutMillis) {
        client.prepareGet(url) {
            header("Range", "bytes=0-0")
        }.execute { response ->
            val status = response.status.value
            val ct = response.headers["Content-Type"]
            when {
                status !in listOf(200, 206) -> UrlCheck.Fail("Range 探测状态码 $status", status)
                ct == null || allowedPrefixes.none { ct.startsWith(it, ignoreCase = true) } ->
                    UrlCheck.Fail("Content-Type 非音频: $ct", status)

                else -> {
                    val total = response.headers["Content-Range"]
                        ?.substringAfter("bytes 0-0/", "")
                        ?.toLongOrNull()
                        ?: response.headers["Content-Length"]?.toLongOrNull()
                    UrlCheck.Ok(status, total, status == 206, ct)
                }
            }
        }
    }

    companion object {
        val AuthFailureStatuses = setOf(
            HttpStatusCode.Unauthorized.value,
            HttpStatusCode.Forbidden.value,
            410,
        )
    }
}

internal fun io.ktor.http.Headers.rangeSupport(): Boolean =
    this["Accept-Ranges"]?.contains("bytes", ignoreCase = true) == true

internal val emptyHeaders = headers { }
