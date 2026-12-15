package app.lxmusic.core.source

import app.lxmusic.core.model.CoreJson
import app.lxmusic.core.model.Quality
import app.lxmusic.core.model.ScriptDeclaration
import app.lxmusic.core.model.parseDeclaration
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.ContentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 单个音源脚本的宿主沙箱（大纲 2.1.2）。
 *
 * - 每个脚本独占一个 QuickJs 实例，跑在 limitedParallelism(1) 调度器上，永不占用 UI 线程（陷阱 10）。
 * - `evaluate` 与 JS 回调异常全部收敛为 [SourceStatus.ERROR]/[SourceStatus.INCOMPATIBLE]，不冒泡到下载队列（B3）。
 * - 收到 inited 前 [fetchMusicUrl] 直接拒绝（B2）。
 */
class SourceHost(
    override val id: String,
    private val displayName: String,
    private val env: LxEnv,
    private val client: HttpClient,
    private val utils: LxUtils,
    private val scope: CoroutineScope,
    private val requestTimeoutMillis: Long = 12_000L,
    private val initTimeoutMillis: Long = 15_000L,
    // 聚合类脚本会串行试很多后端，30s 会提前打断导致「脚本未返回结果」
    private val callTimeoutMillis: Long = 60_000L,
    private val logger: (String) -> Unit = {},
    /** 登录态 Cookie（如 `MUSIC_U=...; __csrf=...`），用于注入脚本头部的 `@wy_cookie` 注解。 */
    private val cookieProvider: () -> String? = { null },
) : AutoCloseable, DeclaredSource {

    private val jsDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val callMutex = Mutex()
    private val initGate = CompletableDeferred<ScriptDeclaration>()
    private var pendingResponse: CompletableDeferred<JsonObject>? = null

    private var qjs: QuickJs? = null

    private val _info = MutableStateFlow(SourceRuntimeInfo(id = id, name = displayName))
    val info: StateFlow<SourceRuntimeInfo> = _info

    /** 脚本 inited 后可用；未 inited 时为 null。 */
    @Volatile
    override var declaration: ScriptDeclaration? = null
        private set

    suspend fun load(scriptUtf8: String): ScriptDeclaration {
        _info.update { it.copy(status = SourceStatus.LOADING, statusDetail = null) }
        val instance = try {
            QuickJs.create(jsDispatcher)
        } catch (t: Throwable) {
            return fail("QuickJs 创建失败: ${t.describe()}")
        }
        instance.evaluationTimeoutMillis = initTimeoutMillis
        qjs = instance

        // 脚本头注解（@wy_cookie 等）只能从 currentScriptInfo.rawScript 读到，
        // 这里把登录态 Cookie 注入头部注释，再作为 rawScript 交给脚本。
        val effectiveScript = injectHeaderCookie(scriptUtf8, cookieProvider())

        try {
            installBindings(instance)
            instance.evaluate<Any?>(LxBootstrap.script(env, displayName, jsStringLiteral(effectiveScript)))
        } catch (t: Throwable) {
            return fail("宿主运行时注入失败: ${t.describe()}")
        }

        try {
            instance.evaluate<Any?>(effectiveScript, "source.js")
        } catch (t: Throwable) {
            // 脚本自身语法/运行期错误只影响本音源（B3）
            return fail("脚本执行异常: ${t.describe()}")
        }

        val decl = withTimeoutOrNull(initTimeoutMillis) { initGate.await() }
            ?: return fail("${initTimeoutMillis}ms 内未收到 inited 事件（可能不是洛雪格式音源脚本）")

        declaration = decl
        val hasMusicUrl = decl.sources.values.any { src ->
            src.actions.isEmpty() || src.actions.any { it.equals("musicUrl", ignoreCase = true) }
        }
        if (!hasMusicUrl) {
            _info.update {
                it.copy(
                    status = SourceStatus.INCOMPATIBLE,
                    statusDetail = "脚本未声明 musicUrl 能力",
                    declaration = decl,
                )
            }
            return decl
        }
        _info.update {
            it.copy(status = SourceStatus.READY, statusDetail = null, declaration = decl)
        }
        return decl
    }

    /**
     * 向脚本索取音频 URL。失败抛 [SourceException]，调用方据此推进回退链。
     */
    suspend fun fetchMusicUrl(request: UrlRequest): JsonObject = callMutex.withLock {
        val instance = qjs ?: throw SourceException(id, "gate", "音源未加载")
        val status = _info.value.status
        if (status != SourceStatus.READY) {
            throw SourceException(id, "gate", "音源状态为 $status，收到 inited 前拒绝请求")
        }

        val payload = buildJsonObject {
            put("source", request.source)
            put("action", "musicUrl")
            put(
                "info",
                buildJsonObject {
                    val type = request.type
                    if (type == null) put("type", JsonNull) else put("type", type)
                    put("musicInfo", request.musicInfo)
                },
            )
            put("quality", request.quality.lxName)
        }

        val deferred = CompletableDeferred<JsonObject>()
        pendingResponse = deferred
        try {
            // dispatch 返回 Promise，宿主不 await（quickjs-kt 不 await promise），
            // 真正的结果由脚本侧 lx.send('response') 回调回填。
            withTimeout(callTimeoutMillis) {
                instance.evaluate<String>("__lxDispatch(${jsStringLiteral(payload.toString())})")
                deferred.await()
            }
        } catch (t: SourceException) {
            markFailure(t.message)
            throw t
        } catch (t: Throwable) {
            markFailure(t.describe())
            throw SourceException(id, "musicUrl", t.describe(), t)
        } finally {
            pendingResponse = null
        }
    }

    fun markSuccess(at: Long) {
        _info.update { it.copy(status = SourceStatus.READY, lastSuccessAt = at, consecutiveFailures = 0, statusDetail = null) }
    }

    private fun markFailure(detail: String?) {
        _info.update {
            it.copy(
                status = if (it.status == SourceStatus.READY) SourceStatus.READY else SourceStatus.ERROR,
                statusDetail = detail,
                consecutiveFailures = it.consecutiveFailures + 1,
            )
        }
    }

    private fun fail(detail: String): ScriptDeclaration {
        qjs?.let { runCatching { it.close() } }
        qjs = null
        logger("[$id] $detail")
        _info.update { it.copy(status = SourceStatus.ERROR, statusDetail = detail) }
        initGate.completeExceptionally(SourceException(id, "load", detail))
        return ScriptDeclaration()
    }

    private fun installBindings(instance: QuickJs) {
        instance.define("__lxHost") {
            function("send") { args: Array<Any?> ->
                handleSend(args)
                ""
            }
            function("log") { args: Array<Any?> ->
                val level = args.getOrNull(0) as? String ?: "log"
                val text = args.getOrNull(1) as? String ?: args.getOrNull(0)?.toString().orEmpty()
                logger("[$id][$level] $text")
                ""
            }
            function("setTimer") { args: Array<Any?> ->
                handleSetTimer(args)
                ""
            }
            function("clearTimer") { args: Array<Any?> ->
                handleClearTimer(args)
                ""
            }
            function("request") { args: Array<Any?> ->
                handleRequest(args)
                ""
            }
            function("crypto") { args: Array<Any?> ->
                handleCrypto(args)
            }
        }
    }

    private fun handleSend(args: Array<Any?>) {
        val event = args.getOrNull(0) as? String ?: return
        val dataText = args.getOrNull(1) as? String
        val data = dataText?.let { runCatching { CoreJson.parseToJsonElement(it) }.getOrNull() }
        when (event) {
            LxEvents.INITED -> {
                val obj = data as? JsonObject ?: JsonObject(emptyMap())
                val decl = parseDeclaration(obj, displayName)
                if (!initGate.isCompleted) initGate.complete(decl)
            }

            LxEvents.RESPONSE -> {
                val obj = data as? JsonObject ?: return
                pendingResponse?.let { if (!it.isCompleted) it.complete(obj) }
            }

            else -> Unit
        }
    }

    private val timerJobs = mutableMapOf<String, Job>()

    /** 脚本侧 setTimeout/setInterval：由宿主排程，回调时再进 JS 执行。 */
    private fun handleSetTimer(args: Array<Any?>) {
        val kind = args.getOrNull(0) as? String ?: return
        val delayMs = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
        val timerId = args.getOrNull(2) as? String ?: return
        timerJobs.remove(timerId)?.cancel()
        timerJobs[timerId] = scope.launch {
            if (kind == "interval") {
                while (isActive) {
                    delay(delayMs.coerceAtLeast(1L))
                    fireTimer(timerId)
                }
            } else {
                delay(delayMs.coerceAtLeast(0L))
                fireTimer(timerId)
                timerJobs.remove(timerId)
            }
        }
    }

    private fun handleClearTimer(args: Array<Any?>) {
        val timerId = args.getOrNull(0) as? String ?: return
        timerJobs.remove(timerId)?.cancel()
    }

    private suspend fun fireTimer(timerId: String) {
        val instance = qjs ?: return
        runCatching { instance.evaluate<Any?>("__lxFireTimer(${jsStringLiteral(timerId)})") }
    }

    private fun handleRequest(args: Array<Any?>) {        val url = args.getOrNull(0) as? String ?: return
        val optionsText = args.getOrNull(1) as? String ?: "{}"
        val callbackId = args.getOrNull(2) as? String ?: return
        if (qjs == null) return
        scope.launch {
            val outcome = runCatching { performHttp(url, optionsText) }
            outcome.fold(
                onSuccess = { (status, headers, body) ->
                    resolveCallback(callbackId, null, body, status, headers)
                },
                onFailure = { t ->
                    resolveCallback(callbackId, t.describe(), null, 0, "{}")
                },
            )
        }
    }

    private suspend fun performHttp(url: String, optionsText: String): Triple<Int, String, String> {
        val options = runCatching { CoreJson.parseToJsonElement(optionsText) as? JsonObject }.getOrNull()
        val method = (options?.get("method") as? JsonPrimitive)?.contentOrNull?.uppercase() ?: "GET"
        val headersObj = options?.get("headers") as? JsonObject
        val bodyText = (options?.get("body") as? JsonPrimitive)?.contentOrNull
        val formObj = options?.get("form") as? JsonObject
        val timeout = ((options?.get("timeout") as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: requestTimeoutMillis)

        val response = withTimeout(timeout) {
            client.request(url) {
                this.method = HttpMethod.parse(method)
                headersObj?.forEach { (k, v) ->
                    (v as? JsonPrimitive)?.contentOrNull?.let { header(k, it) }
                }
                when {
                    formObj != null -> {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody(
                            formObj.entries.joinToString("&") { (k, v) ->
                                "${encodeForm(k)}=${encodeForm((v as? JsonPrimitive)?.contentOrNull.orEmpty())}"
                            },
                        )
                    }

                    bodyText != null -> setBody(bodyText)
                }
            }
        }
        val body = response.bodyAsText()
        val headersJson = buildJsonObject {
            response.headers.entries().forEach { (k, values) ->
                put(k, JsonPrimitive(values.joinToString(",")))
            }
        }.toString()
        return Triple(response.status.value, headersJson, body)
    }

    private suspend fun resolveCallback(
        callbackId: String,
        error: String?,
        body: String?,
        status: Int,
        headersJson: String,
    ) {
        val instance = qjs ?: return
        val call = buildString {
            append("__lxResolveCallback(")
            append(jsStringLiteral(callbackId)).append(", ")
            append(error?.let(::jsStringLiteral) ?: "null").append(", ")
            append(body?.let(::jsStringLiteral) ?: "null").append(", ")
            append(status).append(", ")
            append(jsStringLiteral(headersJson))
            append(")")
        }
        runCatching { instance.evaluate<Any?>(call) }
            .onFailure { logger("[$id] 回调派发失败: ${it.describe()}") }
    }

    private fun handleCrypto(args: Array<Any?>): String? {
        val op = args.getOrNull(0) as? String ?: return null
        val payloadText = args.getOrNull(1) as? String ?: "{}"
        val payload = runCatching { CoreJson.parseToJsonElement(payloadText) as? JsonObject }.getOrNull()
            ?: return null
        fun s(key: String): String = (payload[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

        return runCatching {
            when (op) {
                "md5" -> utils.md5(s("input"))
                "randomBytes" -> utils.base64Encode(utils.randomBytes(s("size").toIntOrNull() ?: 0))
                "aesEncrypt" -> utils.aesEncrypt(
                    mode = s("mode"),
                    padding = "pkcs7",
                    key = String(utils.base64Decode(s("key"))),
                    iv = s("iv").takeIf { it.isNotEmpty() }?.let { String(utils.base64Decode(it)) },
                    data = s("data"),
                    output = "base64",
                )

                "rsaEncrypt" -> utils.rsaEncrypt(s("key"), s("data"), "base64")
                "inflate" -> utils.base64Encode(utils.zlibInflate(utils.base64Decode(s("data"))))
                "deflate" -> utils.base64Encode(utils.zlibDeflate(utils.base64Decode(s("data"))))
                else -> null
            }
        }.getOrNull()
    }

    override fun close() {
        timerJobs.values.forEach { it.cancel() }
        timerJobs.clear()
        pendingResponse?.cancel()
        runCatching { qjs?.close() }
        qjs = null
        _info.update { it.copy(status = SourceStatus.IDLE) }
    }
}

internal fun JsonObject.isError(): Boolean = this["error"] != null

internal fun Throwable.describe(): String = "${this::class.simpleName}: ${message ?: "(no message)"}"

private fun encodeForm(value: String): String = buildString {
    for (ch in value) {
        when {
            ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '*' -> append(ch)
            ch == ' ' -> append('+')
            else -> {
                val code = ch.code
                append('%').append(HEX[(code shr 4) and 0xF]).append(HEX[code and 0xF])
            }
        }
    }
}

private val HEX = "0123456789ABCDEF".toCharArray()

/**
 * 把登录态 Cookie 注入脚本头部注释的 `@wy_cookie` 注解。
 *
 * 社区聚合脚本的头部解析只认顶部 banner 注释里的 `@wy_cookie xxx`，并通过
 * `lx.currentScriptInfo.rawScript` 读取；应用内登录后把 `MUSIC_U; __csrf`
 * 注进去，脚本里的网易云官方后端才能拿到有声/会员曲目地址。
 *
 * - 脚本已显式写了非空 `@wy_cookie` 时保持原样（尊重用户自己的配置）
 * - 没有 banner 头部时补一个，并保证 banner 位于字符串开头（脚本头部正则锚定行首）
 */
internal fun injectHeaderCookie(script: String, cookie: String?): String {
    val value = cookie?.trim().orEmpty()
    if (value.isEmpty()) return script

    val annot = Regex("""@wy_cookie[ \t]+([^\n]*)""")
    val existing = annot.find(script)?.groupValues?.get(1)?.trim()
    if (existing != null) {
        if (existing.isNotEmpty() && existing != "null") return script
        // 占位空值（脚本模板常见）：就地替换，不能追加第二行（脚本只认第一条）
        return annot.replaceFirst(script, "@wy_cookie " + Regex.escapeReplacement(value))
    }

    var body = script
    val start = body.indexOf("/*!")
    if (start > 0 && body.substring(0, start).isBlank()) body = body.substring(start)
    val at = body.indexOf("/*!")

    if (at == 0) {
        val end = body.indexOf("*/", 3)
        if (end > 0) {
            val head = body.substring(0, end)
            val tail = body.substring(end)
            return "$head\n * @wy_cookie $value\n$tail"
        }
    }
    return "/*!\n * @wy_cookie $value\n */\n$body"
}

internal fun jsStringLiteral(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            '\u2028' -> append("\\u2028")
            '\u2029' -> append("\\u2029")
            else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
    }
    append('"')
}

fun parseResponseQuality(response: JsonObject, fallback: Quality): Quality {
    val data = response["data"] as? JsonObject
    val raw = (data?.get("quality") as? JsonPrimitive)?.contentOrNull
        ?: (response["quality"] as? JsonPrimitive)?.contentOrNull
    return Quality.fromLx(raw) ?: fallback
}
