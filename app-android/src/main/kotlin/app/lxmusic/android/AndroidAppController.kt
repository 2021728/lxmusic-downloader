package app.lxmusic.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.lxmusic.core.download.AndroidSinkFactory
import app.lxmusic.core.download.DownloadEngine
import app.lxmusic.core.download.DownloadFailedException
import app.lxmusic.core.download.DownloadJob
import app.lxmusic.core.download.DownloadListener
import app.lxmusic.core.download.FetchedUrl
import app.lxmusic.core.db.createAndroidTaskStore
import app.lxmusic.core.download.SourceUrlProvider
import app.lxmusic.core.download.UrlRefresher
import app.lxmusic.core.metadata.AndroidAudioVerifier
import app.lxmusic.core.metadata.AndroidTagWriter
import app.lxmusic.core.metadata.TagWriteMode
import app.lxmusic.core.metadata.TrackMetadata
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.netease.NeteaseApi
import app.lxmusic.core.netease.PlaylistUrl
import app.lxmusic.core.netease.QrPollResult
import app.lxmusic.core.netease.encodeQr
import app.lxmusic.core.netease.NeteaseException
import app.lxmusic.core.netease.NeteaseTrack
import app.lxmusic.core.netease.Weapi
import app.lxmusic.core.platform.JvmCrypto
import app.lxmusic.core.platform.platformHttpClient
import app.lxmusic.core.source.Candidate
import app.lxmusic.core.source.FallbackMode
import app.lxmusic.core.source.LxEnv
import app.lxmusic.core.source.SourceEntry
import app.lxmusic.core.source.SourceHost
import app.lxmusic.core.source.SourceRegistry
import app.lxmusic.core.source.SourceResolver
import app.lxmusic.core.source.SourceStatus
import app.lxmusic.core.source.SourceStore
import app.lxmusic.core.source.UrlRequest
import app.lxmusic.core.source.parseResponseQuality
import app.lxmusic.ui.AppActions
import app.lxmusic.ui.AppUiState
import app.lxmusic.ui.Screen
import app.lxmusic.ui.QrDialogUi
import app.lxmusic.ui.SettingsUi
import app.lxmusic.ui.SourceUi
import app.lxmusic.ui.TaskUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class AndroidAppController(private val context: Context) : AppActions {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = platformHttpClient()
    private val crypto = JvmCrypto()
    private val settingsFile = File(context.filesDir, "settings.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val sourceStore = object : SourceStore {
        private val file = File(context.filesDir, "sources.json")
        override suspend fun load(): List<SourceEntry> =
            if (!file.exists()) emptyList()
            else runCatching { json.decodeFromString<List<SourceEntry>>(file.readText()) }.getOrDefault(emptyList())

        override suspend fun save(entries: List<SourceEntry>) {
            runCatching { file.writeText(json.encodeToString(entries)) }
        }
    }

    private val registry = SourceRegistry(sourceStore) { entry ->
        SourceHost(
            id = entry.id,
            displayName = entry.name,
            env = LxEnv.MOBILE,
            client = client,
            utils = crypto,
            scope = scope,
            cookieProvider = { _state.value.settings.neteaseCookie },
        )
    }
    private val resolver = SourceResolver(registry)
    private val validator = AudioUrlValidator(client)
    private val refresher = UrlRefresher()
    private val taskStore = createAndroidTaskStore(context)
    private val netease = NeteaseApi(client, Weapi(crypto), initialCookie = loadSettings().neteaseCookie)

    private lateinit var sinkFactory: AndroidSinkFactory
    private lateinit var engine: DownloadEngine
    private var songSemaphore = Semaphore(2)
    private val jobs = mutableMapOf<String, kotlinx.coroutines.Job>()
    private val taskStates = mutableMapOf<String, TaskUi>()
    private val taskRuntime = mutableMapOf<String, NeteaseTrack>()

    private val _state = MutableStateFlow(AppUiState(settings = loadSettings()))
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    init {
        sinkFactory = AndroidSinkFactory(
            context = context,
            relativeSubDir = { "音乐" },
            template = { _state.value.settings.namingTemplate },
        )
        engine = DownloadEngine(
            client = client,
            resolver = resolver,
            provider = object : SourceUrlProvider {
                override suspend fun fetch(candidate: Candidate, musicInfo: MusicInfo): FetchedUrl {
                    val host = registry.host(candidate.sourceId)
                        ?: throw IllegalStateException("音源未加载")
                    val type = host.declaration?.sources?.get(candidate.sourceKey)?.type
                    val response = host.fetchMusicUrl(
                        UrlRequest(candidate.sourceKey, candidate.quality, musicInfo.raw, type),
                    )
                    val data = response["data"] as? JsonObject
                    val url = (data?.get("url") as? JsonPrimitive)?.contentOrNull
                        ?: throw IllegalStateException("脚本响应缺少 data.url")
                    host.markSuccess(System.currentTimeMillis())
                    return FetchedUrl(url, parseResponseQuality(response, candidate.quality))
                }
            },
            validator = validator,
            refresher = refresher,
            sinkFactory = sinkFactory,
            tagWriter = AndroidTagWriter(
                mode = {
                    if (_state.value.settings.compatibilityMode) TagWriteMode.COMPATIBILITY else TagWriteMode.STANDARD
                },
                coverDimension = { _state.value.settings.coverSize },
            ),
            verifier = AndroidAudioVerifier(),
            store = taskStore,
            clock = { System.currentTimeMillis() },
            chunkConcurrency = _state.value.settings.chunkConcurrency,
        )
        scope.launch {
            runCatching { registry.restore() }
            publishSources()
        }
        scope.launch { restoreLogin() }
    }

    /** 启动时用已保存的 Cookie 恢复登录态（失效则静默降级为未登录）。 */
    private suspend fun restoreLogin() {
        if (_state.value.settings.neteaseCookie.isNullOrBlank()) return
        runCatching { netease.account() }
            .onSuccess { account ->
                if (account != null) {
                    _state.update { it.copy(neteaseLoggedIn = true, neteaseAccount = account.nickname) }
                    refreshPlaylists()
                }
            }
    }

    private fun loadSettings(): SettingsUi =
        if (settingsFile.exists()) {
            runCatching { json.decodeFromString<SettingsUi>(settingsFile.readText()) }.getOrDefault(SettingsUi())
        } else {
            SettingsUi()
        }

    private fun saveSettings(settings: SettingsUi) {
        runCatching { settingsFile.writeText(json.encodeToString(settings)) }
    }

    override fun selectScreen(screen: Screen) = _state.update { it.copy(screen = screen) }

    fun importSourceText(text: String, fileName: String) {
        scope.launch {
            val name = Regex("@name\\s+(.+)").find(text)?.groupValues?.get(1)?.trim() ?: fileName
            val version = Regex("@version\\s+(.+)").find(text)?.groupValues?.get(1)?.trim()
            val author = Regex("@author\\s+(.+)").find(text)?.groupValues?.get(1)?.trim()
            val entry = SourceEntry(
                id = crypto.md5(text + fileName),
                name = name,
                script = text,
                version = version,
                author = author,
                enabled = true,
                addedAt = System.currentTimeMillis(),
            )
            registry.import(entry) // 内部已完成脚本加载
            publishSources()
            message("已导入音源：$name")
        }
    }

    override fun importSource() = message("请通过「导入音源」按钮选择 .js 脚本")

    override fun toggleSource(id: String, enabled: Boolean) {
        scope.launch {
            registry.setEnabled(id, enabled)
            publishSources()
        }
    }

    override fun removeSource(id: String) {
        scope.launch {
            registry.remove(id)
            publishSources()
        }
    }

    override fun reloadSources() {
        scope.launch {
            registry.restore()
            publishSources()
        }
    }

    private fun publishSources() {
        val list = registry.entries.value.map { entry ->
            val info = registry.host(entry.id)?.info?.value
            SourceUi(
                id = entry.id,
                name = entry.name,
                version = entry.version,
                author = entry.author,
                declaredSources = info?.declaration?.sources?.keys?.joinToString(" / ").orEmpty(),
                declaredQualities = info?.declaration?.sources?.values?.flatMap { it.qualities }?.distinct()?.joinToString(" / ").orEmpty(),
                status = info?.status ?: SourceStatus.IDLE,
                detail = info?.statusDetail,
                enabled = entry.enabled,
                lastSuccessText = info?.lastSuccessAt?.let { "已成功" } ?: "暂无",
                consecutiveFailures = info?.consecutiveFailures ?: 0,
            )
        }
        _state.update { it.copy(sources = list) }
    }

    override fun setQuality(quality: Quality) = updateSettings { it.copy(defaultQuality = quality) }
    override fun setFallbackMode(mode: FallbackMode) = updateSettings { it.copy(fallbackMode = mode) }
    override fun setSongConcurrency(value: Int) {
        songSemaphore = Semaphore(value)
        updateSettings { it.copy(songConcurrency = value) }
    }

    override fun setChunkConcurrency(value: Int) = updateSettings { it.copy(chunkConcurrency = value) }
    override fun setNamingTemplate(value: String) = updateSettings { it.copy(namingTemplate = value) }
    override fun setCompatibilityMode(value: Boolean) = updateSettings { it.copy(compatibilityMode = value) }
    override fun chooseDownloadDir() = message("Android 下载目录固定为 Download/LXMusicDownloader（MediaStore）")

    private fun updateSettings(block: (SettingsUi) -> SettingsUi) {
        _state.update { it.copy(settings = block(it.settings)) }
        saveSettings(_state.value.settings)
    }

    override fun loginCookie(cookie: String) {
        scope.launch {
            try {
                netease.setCookie(cookie)
                val account = netease.account()
                _state.update {
                    it.copy(
                        neteaseLoggedIn = true,
                        neteaseAccount = account?.nickname ?: "已登录",
                        settings = it.settings.copy(neteaseCookie = netease.sessionCookie),
                    )
                }
                saveSettings(_state.value.settings)
                scope.launch { runCatching { registry.restore() } }
                refreshPlaylists()
            } catch (e: NeteaseException) {
                _state.update { it.copy(neteaseLoggedIn = false) }
                message(e.message ?: "登录失败")
            }
        }
    }

    private var qrJob: kotlinx.coroutines.Job? = null

    /** 扫码登录：本地渲染二维码，2s 轮询扫码状态（D3）。 */
    override fun openQrLogin() {
        qrJob?.cancel()
        qrJob = scope.launch {
            try {
                val session = netease.qrCreate()
                _state.update {
                    it.copy(qr = QrDialogUi(encodeQr(session.content, 45), "请用网易云 App 扫码"))
                }
                var failures = 0
                while (isActive) {
                    delay(1_200)
                    when (val result = netease.qrPoll(session.key)) {
                        QrPollResult.Waiting -> setQrStatus("等待扫码…")
                        QrPollResult.Scanned -> setQrStatus("已扫码，请在手机上确认")
                        QrPollResult.Authorized -> {
                            closeQrLogin()
                            val account = runCatching { netease.account() }.getOrNull()
                            _state.update {
                                it.copy(
                                    neteaseLoggedIn = true,
                                    neteaseAccount = account?.nickname ?: "已登录",
                                    settings = it.settings.copy(neteaseCookie = netease.sessionCookie),
                                )
                            }
                            saveSettings(_state.value.settings)
                            scope.launch { runCatching { registry.restore() } }
                            refreshPlaylists()
                            message("扫码登录成功")
                            break
                        }

                        QrPollResult.Expired -> {
                            setQrStatus("二维码已过期，请刷新", expired = true)
                            break
                        }

                        is QrPollResult.Failed -> {
                            if (result.code == 8821) {
                                // 网易云对网页扫码有风控，确认阶段会被直接拒绝
                                setQrStatus(
                                    "网易云拦截了网页扫码（8821）。请改用「Cookie 导入」：浏览器登录 music.163.com → F12 → Application → Cookies → 复制 MUSIC_U 与 __csrf",
                                    expired = true,
                                )
                                break
                            }
                            // 8821 之类多为限频/风控，退避重试而不是直接判死
                            failures++
                            if (failures >= 3) {
                                setQrStatus(
                                    "登录失败：${result.message ?: result.code}（已重试 $failures 次，可点重新获取）",
                                )
                                break
                            }
                            setQrStatus("状态异常，${result.message ?: result.code}，重试中…")
                            delay(2_000L * failures)
                        }
                    }
                }
            } catch (t: Throwable) {
                setQrStatus("获取二维码失败：${t.message}")
            }
        }
    }

    override fun refreshQr() {
        closeQrLogin()
        openQrLogin()
    }

    override fun closeQrLogin() {
        qrJob?.cancel()
        qrJob = null
        _state.update { it.copy(qr = null) }
    }

    override fun openPlaylistByUrl(url: String) {
        val id = PlaylistUrl.parse(url)
        if (id == null) {
            message("没识别到歌单 ID，请粘贴 music.163.com 的歌单链接或纯数字 ID")
            return
        }
        openPlaylist(id)
    }

    private fun setQrStatus(status: String, expired: Boolean = false) = _state.update {
        it.copy(qr = it.qr?.copy(status = status, expired = expired) ?: QrDialogUi(null, status, expired))
    }

    override fun refreshPlaylists() {
        scope.launch {
            runCatching {
                val account = netease.account() ?: throw NeteaseException("未登录")
                netease.playlists(account.userId)
            }.onSuccess { list -> _state.update { it.copy(playlists = list) } }
                .onFailure { message("获取歌单失败：${it.message}") }
        }
    }

    override fun openPlaylist(id: Long) {
        scope.launch {
            runCatching { netease.playlistDetail(id) }
                .onSuccess { tracks ->
                    _state.update {
                        it.copy(tracks = tracks, selectedPlaylist = it.playlists.firstOrNull { p -> p.id == id }?.name)
                    }
                }
                .onFailure { message("歌单详情失败：${it.message}") }
        }
    }

    override fun enqueueSelectedPlaylist() {
        _state.value.tracks.forEach { enqueueTrack(it) }
        _state.update { it.copy(screen = Screen.QUEUE) }
    }

    override fun enqueueTrack(track: NeteaseTrack) {
        val quality = _state.value.settings.defaultQuality
        if (!resolver.targetSupported("wy", quality)) {
            message("没有音源声明 ${quality.label}，将按回退链降级")
        }
        val taskId = UUID.randomUUID().toString()
        taskRuntime[taskId] = track
        updateTask(
            TaskUi(
                id = taskId,
                title = track.name,
                artist = track.artists.joinToString("/"),
                state = DownloadState.QUEUED,
                progress = 0f,
                downloadedText = "等待中",
                speedText = null,
                detail = null,
                fallbackBadge = null,
                targetQuality = quality,
                actualQuality = null,
                filePath = null,
                canPause = false,
                canRetry = false,
                canOpen = false,
            ),
        )
        start(taskId)
    }

    private fun start(taskId: String) {
        val track = taskRuntime[taskId] ?: return
        jobs[taskId]?.cancel()
        jobs[taskId] = scope.launch {
            songSemaphore.withPermit {
                val previous = taskStore.load(taskId)
                val quality = _state.value.settings.defaultQuality
                val metadata = buildMetadata(track, quality)
                val job = DownloadJob(
                    taskId = taskId,
                    musicInfo = track.toMusicInfo(),
                    songSource = "wy",
                    targetQuality = quality,
                    metadata = metadata,
                    mode = _state.value.settings.fallbackMode,
                    resumePath = previous?.filePath?.takeIf { File(it).exists() && it.startsWith(context.cacheDir.absolutePath) },
                )
                val listener = object : DownloadListener {
                    private var lastBytes = 0L
                    private var lastAt = System.currentTimeMillis()

                    override suspend fun onState(state: DownloadState, detail: String?) {
                        patch(taskId) { it.copy(state = state, canPause = state.isRunning) }
                    }

                    override suspend fun onProgress(downloaded: Long, total: Long) {
                        val now = System.currentTimeMillis()
                        val elapsed = (now - lastAt).coerceAtLeast(200)
                        val speed = (downloaded - lastBytes) * 1000 / elapsed
                        lastBytes = downloaded
                        lastAt = now
                        patch(taskId) {
                            it.copy(
                                progress = if (total > 0) downloaded.toFloat() / total else 0f,
                                downloadedText = "${downloaded / 1024 / 1024}MB / ${total / 1024 / 1024}MB",
                                speedText = "${speed / 1024} KB/s",
                            )
                        }
                    }

                    override suspend fun onFallback(from: Quality, to: Quality, reason: String) {
                        patch(taskId) { it.copy(fallbackBadge = "${from.label} → ${to.label}") }
                    }
                }

                try {
                    val outcome = engine.download(job, listener)
                    val verification = outcome.verification
                    if (verification != null && !verification.ok) {
                        patch(taskId) {
                            it.copy(
                                state = DownloadState.METADATA_VERIFY_FAILED,
                                actualQuality = outcome.actualQuality,
                                filePath = outcome.handle.filePath,
                                detail = verification.failures.joinToString("；"),
                                canPause = false,
                                canRetry = true,
                                canOpen = false,
                            )
                        }
                    } else {
                        val uri = sinkFactory.publish(outcome.handle, "音乐")
                        patch(taskId) {
                            it.copy(
                                state = DownloadState.COMPLETED,
                                progress = 1f,
                                actualQuality = outcome.actualQuality,
                                filePath = uri?.toString() ?: outcome.handle.filePath,
                                canPause = false,
                                canOpen = true,
                            )
                        }
                    }
                } catch (e: DownloadFailedException) {
                    patch(taskId) {
                        it.copy(
                            state = DownloadState.FAILED,
                            detail = e.failures.joinToString("；") { "${it.candidate}: ${it.reason}" },
                            canRetry = true,
                            canPause = false,
                        )
                    }
                } catch (e: Throwable) {
                    patch(taskId) {
                        it.copy(state = DownloadState.FAILED, detail = e.message, canRetry = true, canPause = false)
                    }
                }
            }
        }
    }

    override fun pauseTask(id: String) {
        jobs.remove(id)?.cancel()
        patch(id) { it.copy(state = DownloadState.PAUSED, canPause = false) }
    }

    override fun resumeTask(id: String) = start(id)
    override fun retryTask(id: String) = start(id)

    override fun openFile(id: String) {
        val path = taskStates[id]?.filePath ?: return
        runCatching {
            val intent = if (path.startsWith("content://")) {
                android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(android.net.Uri.parse(path), "audio/*")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(android.net.Uri.fromFile(File(path)), "audio/*")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
    }

    override fun openFolder(id: String) = message("文件位于 Download/LXMusicDownloader")
    override fun dismissMessage() = _state.update { it.copy(message = null) }

    private suspend fun buildMetadata(track: NeteaseTrack, quality: Quality): TrackMetadata {
        val lyrics = runCatching { netease.lyric(track.id) }.getOrNull()
        val cover = track.coverUrl?.let { url ->
            runCatching { netease.cover(url, _state.value.settings.coverSize) }.getOrNull()?.let(::toJpeg)
        }
        return TrackMetadata(
            title = track.name,
            artists = track.artists.ifEmpty { listOf("未知艺术家") },
            album = track.album.ifBlank { "未知专辑" },
            albumArtist = track.artists.firstOrNull() ?: "Various Artists",
            coverJpeg = cover,
            lyricsLrc = lyrics,
            quality = quality,
        )
    }

    private fun toJpeg(bytes: ByteArray): ByteArray? = runCatching {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val size = _state.value.settings.coverSize
        val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
        ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }.getOrNull()

    private fun patch(id: String, block: (TaskUi) -> TaskUi) {
        val current = taskStates[id] ?: return
        updateTask(block(current))
    }

    private fun updateTask(task: TaskUi) {
        taskStates[task.id] = task
        _state.update { s ->
            val list = s.tasks.toMutableList()
            val index = list.indexOfFirst { it.id == task.id }
            if (index >= 0) list[index] = task else list.add(0, task)
            s.copy(tasks = list)
        }
    }

    private fun message(text: String) = _state.update { it.copy(message = text) }
}
