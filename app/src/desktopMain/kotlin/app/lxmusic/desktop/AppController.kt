package app.lxmusic.desktop

import app.lxmusic.core.download.DesktopSinkFactory
import app.lxmusic.core.download.DownloadEngine
import app.lxmusic.core.download.DownloadFailedException
import app.lxmusic.core.download.DownloadJob
import app.lxmusic.core.download.DownloadListener
import app.lxmusic.core.download.FetchedUrl
import app.lxmusic.core.db.createDesktopTaskStore
import app.lxmusic.core.download.SourceUrlProvider
import app.lxmusic.core.download.UrlRefresher
import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.metadata.DesktopAudioVerifier
import app.lxmusic.core.metadata.JaudiotaggerTagWriter
import app.lxmusic.core.metadata.TagWriteMode
import app.lxmusic.core.metadata.TrackMetadata
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.MusicInfo
import app.lxmusic.core.model.Quality
import app.lxmusic.core.net.AudioUrlValidator
import app.lxmusic.core.netease.NeteaseApi
import app.lxmusic.core.netease.NeteaseException
import app.lxmusic.core.netease.NeteaseTrack
import app.lxmusic.core.netease.PlaylistSummary
import app.lxmusic.core.netease.PlaylistUrl
import app.lxmusic.core.netease.QrPollResult
import app.lxmusic.core.netease.encodeQr
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import app.lxmusic.ui.QrDialogUi
import app.lxmusic.core.netease.Weapi
import app.lxmusic.core.platform.JvmCrypto
import app.lxmusic.core.source.Candidate
import app.lxmusic.core.source.FallbackMode
import app.lxmusic.core.source.LxEnv
import app.lxmusic.core.source.SourceEntry
import app.lxmusic.core.source.SourceHost
import app.lxmusic.core.source.SourceRegistry
import app.lxmusic.core.source.SourceResolver
import app.lxmusic.core.source.SourceStatus
import app.lxmusic.core.source.UrlRequest
import app.lxmusic.ui.AppActions
import app.lxmusic.ui.AppUiState
import app.lxmusic.ui.Screen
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.imageio.ImageIO
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.awt.RenderingHints
import java.awt.image.BufferedImage

class AppController : AppActions {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dataDir = appDataDir()
    private val settingsStore = SettingsStore(File(dataDir, "settings.json"))
    private val storedSettings = settingsStore.load()

    private val client = desktopHttpClient()
    private val crypto = JvmCrypto()

    private val registry = SourceRegistry(JsonSourceStore(File(dataDir, "sources.json"))) { entry ->
        SourceHost(
            id = entry.id,
            displayName = entry.name,
            env = LxEnv.DESKTOP,
            client = client,
            utils = crypto,
            scope = scope,
            cookieProvider = { _state.value.settings.neteaseCookie },
        )
    }
    private val resolver = SourceResolver(registry)
    private val validator = AudioUrlValidator(client)
    private val refresher = UrlRefresher()
    private val taskStore = createDesktopTaskStore(File(dataDir, "tasks.db"))
    private val netease = NeteaseApi(client, Weapi(crypto), initialCookie = storedSettings.neteaseCookie)

    private val jobs = mutableMapOf<String, kotlinx.coroutines.Job>()
    private var songSemaphore = Semaphore(storedSettings.songConcurrency)

    private val engine = DownloadEngine(
        client = client,
        resolver = resolver,
        provider = RegistryUrlProvider(registry),
        validator = validator,
        refresher = refresher,
        sinkFactory = DesktopSinkFactory(
            rootDir = { File(_state.value.settings.downloadDir.ifBlank { defaultDownloadDir().absolutePath }) },
            template = { _state.value.settings.namingTemplate },
        ),
        tagWriter = JaudiotaggerTagWriter(
            mode = {
                if (_state.value.settings.compatibilityMode) TagWriteMode.COMPATIBILITY else TagWriteMode.STANDARD
            },
            coverDimension = { _state.value.settings.coverSize },
        ),
        verifier = DesktopAudioVerifier(),
        store = taskStore,
        clock = { System.currentTimeMillis() },
        chunkConcurrency = storedSettings.chunkConcurrency,
    )

    private val _state = MutableStateFlow(
        AppUiState(
            settings = storedSettings.copy(downloadDir = storedSettings.downloadDir.ifBlank { defaultDownloadDir().absolutePath }),
        ),
    )
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    private val taskStates = mutableMapOf<String, TaskUi>()
    private val taskInputs = mutableMapOf<String, TrackInput>()

    init {
        scope.launch {
            runCatching { registry.restore() }
            publishSources()
        }
        scope.launch { restoreQueue() }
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

    /** 重启后把未完成的任务放回队列（C3：从 segmentStateJson + 原文件续传）。 */
    private suspend fun restoreQueue() {
        val pending = runCatching {
            taskStore.loadAll().filter {
                it.state == DownloadState.DOWNLOADING || it.state == DownloadState.PAUSED ||
                    it.state == DownloadState.QUEUED || it.state == DownloadState.PROBING
            }
        }.getOrDefault(emptyList())

        pending.forEach { record ->
            val input = record.toTrackInput() ?: return@forEach
            taskInputs[record.id] = input
            updateTask(
                TaskUi(
                    id = record.id,
                    title = input.title,
                    artist = input.artist,
                    state = DownloadState.PAUSED,
                    progress = if (record.totalBytes > 0) {
                        record.downloadedBytes.toFloat() / record.totalBytes
                    } else {
                        0f
                    },
                    downloadedText = "${record.downloadedBytes / 1024 / 1024}MB / ${record.totalBytes / 1024 / 1024}MB",
                    speedText = null,
                    detail = "上次未完成，可继续",
                    fallbackBadge = null,
                    targetQuality = record.targetQuality,
                    actualQuality = record.actualQuality,
                    filePath = record.filePath,
                    canPause = false,
                    canRetry = true,
                    canOpen = record.filePath?.let { File(it).exists() } ?: false,
                ),
            )
        }
        if (pending.isNotEmpty()) message("已恢复 ${pending.size} 个未完成任务")
    }

    // ---------------- 音源 ----------------

    override fun selectScreen(screen: Screen) = _state.update { it.copy(screen = screen) }

    override fun importSource() {
        val file = pickFile("选择洛雪音源脚本", "js") ?: return
        scope.launch {
            val text = runCatching { file.readText() }.getOrElse {
                message("读取脚本失败：${it.message}")
                return@launch
            }
            val name = Regex("@name\\s+(.+)").find(text)?.groupValues?.get(1)?.trim()
                ?: file.nameWithoutExtension
            val version = Regex("@version\\s+(.+)").find(text)?.groupValues?.get(1)?.trim()
            val author = Regex("@author\\s+(.+)").find(text)?.groupValues?.get(1)?.trim()
            val entry = SourceEntry(
                id = crypto.md5(text + file.name),
                name = name,
                script = text,
                scriptPath = file.absolutePath,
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
        val runtime = registry.hostRuntimeSnapshot()
        val list = registry.entries.value.map { entry ->
            val info = runtime[entry.id]
            SourceUi(
                id = entry.id,
                name = entry.name,
                version = entry.version,
                author = entry.author,
                declaredSources = info?.declaration?.sources?.keys?.joinToString(" / ").orEmpty(),
                declaredQualities = info?.declaration?.sources?.values
                    ?.flatMap { it.qualities }?.distinct()?.joinToString(" / ").orEmpty(),
                status = info?.status ?: SourceStatus.IDLE,
                detail = info?.statusDetail,
                enabled = entry.enabled,
                lastSuccessText = info?.lastSuccessAt?.let(::formatTime) ?: "暂无",
                consecutiveFailures = info?.consecutiveFailures ?: 0,
            )
        }
        _state.update { it.copy(sources = list) }
    }

    // ---------------- 设置 ----------------

    override fun setQuality(quality: Quality) = updateSettings { it.copy(defaultQuality = quality) }

    override fun setFallbackMode(mode: FallbackMode) = updateSettings { it.copy(fallbackMode = mode) }

    override fun setSongConcurrency(value: Int) {
        songSemaphore = Semaphore(value)
        updateSettings { it.copy(songConcurrency = value) }
    }

    override fun setChunkConcurrency(value: Int) = updateSettings { it.copy(chunkConcurrency = value) }

    override fun setNamingTemplate(value: String) = updateSettings { it.copy(namingTemplate = value) }

    override fun setCompatibilityMode(value: Boolean) = updateSettings { it.copy(compatibilityMode = value) }

    override fun chooseDownloadDir() {
        val dir = pickDirectory() ?: return
        updateSettings { it.copy(downloadDir = dir.absolutePath) }
    }

    private fun updateSettings(block: (SettingsUi) -> SettingsUi) {
        _state.update { it.copy(settings = block(it.settings)) }
        settingsStore.save(_state.value.settings)
    }

    // ---------------- 网易云 ----------------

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
                settingsStore.save(_state.value.settings)
                scope.launch { runCatching { registry.restore() } }
                refreshPlaylists()
            } catch (e: NeteaseException) {
                _state.update { it.copy(neteaseLoggedIn = false, neteaseAccount = null) }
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
                    val result = netease.qrPoll(session.key)
                    println("[qr] poll -> " + result)
                    when (result) {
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
                            settingsStore.save(_state.value.settings)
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

    override fun refreshPlaylists() {        scope.launch {
            runCatching {
                val account = netease.account() ?: throw NeteaseException("未登录或 Cookie 失效")
                netease.playlists(account.userId)
            }.onSuccess { list ->
                _state.update { it.copy(playlists = list) }
            }.onFailure { message("获取歌单失败：${it.message}") }
        }
    }

    override fun openPlaylist(id: Long) {
        scope.launch {
            runCatching { netease.playlistDetail(id) }
                .onSuccess { tracks ->
                    val name = _state.value.playlists.firstOrNull { it.id == id }?.name
                    _state.update { it.copy(tracks = tracks, selectedPlaylist = name) }
                }
                .onFailure { message("歌单详情失败：${it.message}") }
        }
    }

    override fun enqueueSelectedPlaylist() {
        val tracks = _state.value.tracks
        if (tracks.isEmpty()) return
        tracks.forEach { enqueueTrack(it) }
        _state.update { it.copy(screen = Screen.QUEUE) }
    }

    override fun enqueueTrack(track: NeteaseTrack) {
        val quality = _state.value.settings.defaultQuality
        if (!resolver.targetSupported("wy", quality)) {
            message("没有已启用的音源声明 ${quality.label}，将按回退链降级")
        }
        val taskId = UUID.randomUUID().toString()
        taskInputs[taskId] = TrackInput(
            musicInfo = track.toMusicInfo(),
            title = track.name,
            artist = track.artists.joinToString("/"),
            album = track.album,
            coverUrl = track.coverUrl,
            neteaseId = track.id,
        )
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
        val input = taskInputs[taskId] ?: return
        jobs[taskId]?.cancel()
        jobs[taskId] = scope.launch {
            songSemaphore.withPermit {
                val previous = taskStore.load(taskId)
                val quality = _state.value.settings.defaultQuality
                val metadata = buildMetadata(input, quality)
                val job = DownloadJob(
                    taskId = taskId,
                    musicInfo = input.musicInfo,
                    songSource = "wy",
                    targetQuality = quality,
                    metadata = metadata,
                    mode = _state.value.settings.fallbackMode,
                    resumePath = previous?.filePath?.takeIf { File(it).exists() },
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
                        val speed = ((downloaded - lastBytes) * 1000 / elapsed)
                        lastBytes = downloaded
                        lastAt = now
                        patch(taskId) {
                            it.copy(
                                progress = if (total > 0) (downloaded.toFloat() / total) else 0f,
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
                                canOpen = true,
                            )
                        }
                    } else {
                        patch(taskId) {
                            it.copy(
                                state = DownloadState.COMPLETED,
                                progress = 1f,
                                actualQuality = outcome.actualQuality,
                                filePath = outcome.handle.filePath,
                                detail = null,
                                canPause = false,
                                canRetry = false,
                                canOpen = true,
                            )
                        }
                    }
                } catch (e: DownloadFailedException) {
                    patch(taskId) {
                        it.copy(
                            state = DownloadState.FAILED,
                            detail = e.failures.joinToString("；") { "${it.candidate}: ${it.reason}" },
                            canPause = false,
                            canRetry = true,
                        )
                    }
                } catch (e: Throwable) {
                    patch(taskId) {
                        it.copy(state = DownloadState.FAILED, detail = e.message, canPause = false, canRetry = true)
                    }
                }
            }
        }
    }

    override fun pauseTask(id: String) {
        jobs.remove(id)?.cancel()
        patch(id) { it.copy(state = DownloadState.PAUSED, canPause = false, detail = "已暂停，可继续从断点续传") }
    }

    override fun resumeTask(id: String) = start(id)

    override fun retryTask(id: String) = start(id)

    override fun openFile(id: String) {
        val path = taskStates[id]?.filePath ?: return
        runCatching { Desktop.getDesktop().open(File(path)) }
    }

    override fun openFolder(id: String) {
        val path = taskStates[id]?.filePath ?: return
        runCatching {
            val dir = File(path).parentFile
            if (dir != null) Desktop.getDesktop().browse(dir.toURI()) else Desktop.getDesktop().browse(URI("file://"))
        }
    }

    override fun dismissMessage() = _state.update { it.copy(message = null) }

    // ---------------- 内部 ----------------

    private suspend fun buildMetadata(input: TrackInput, quality: Quality): TrackMetadata {
        val artists = input.musicInfo.artists
        val lyrics = input.neteaseId?.let { id -> runCatching { netease.lyric(id) }.getOrNull() }
        val cover = input.coverUrl?.let { url ->
            runCatching { netease.cover(url, _state.value.settings.coverSize) }.getOrNull()?.let(::normalizeCover)
        }
        return TrackMetadata(
            title = input.title,
            artists = artists.ifEmpty { listOf(input.artist.ifBlank { "未知艺术家" }) },
            album = input.album.ifBlank { "未知专辑" },
            albumArtist = artists.firstOrNull() ?: "Various Artists",
            coverJpeg = cover,
            lyricsLrc = lyrics,
            quality = quality,
        )
    }

    /** 统一转 JPEG + 目标尺寸（E4）。 */
    private fun normalizeCover(bytes: ByteArray): ByteArray? = runCatching {
        val source = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
        val size = _state.value.settings.coverSize
        val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = scaled.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(source, 0, 0, size, size, null)
        g.dispose()
        ByteArrayOutputStream().also { ImageIO.write(scaled, "jpg", it) }.toByteArray()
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

    private fun formatTime(epochMillis: Long): String =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMillis))

    private fun pickFile(title: String, extension: String): File? {
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = title
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("$extension 脚本", extension)
        }
        return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }

    private fun pickDirectory(): File? {
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = "选择下载目录"
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
        }
        return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }
}

private data class TrackInput(
    val musicInfo: MusicInfo,
    val title: String,
    val artist: String,
    val album: String,
    val coverUrl: String?,
    val neteaseId: Long?,
)

/** 从落库的 musicInfoJson 还原任务输入（用于重启恢复）。 */
private fun app.lxmusic.core.download.TaskRecord.toTrackInput(): TrackInput? {
    val obj = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(musicInfoJson) as kotlinx.serialization.json.JsonObject
    }.getOrNull() ?: return null
    val info = MusicInfo(obj)
    return TrackInput(
        musicInfo = info,
        title = info.name.ifBlank { "未知歌曲" },
        artist = info.rawSinger,
        album = info.albumName,
        coverUrl = info.picUrl,
        neteaseId = info.songmid?.toLongOrNull(),
    )
}

/** registry 的运行态快照（Map<entryId, info>）。 */
private fun SourceRegistry.hostRuntimeSnapshot(): Map<String, app.lxmusic.core.source.SourceRuntimeInfo> {
    val out = mutableMapOf<String, app.lxmusic.core.source.SourceRuntimeInfo>()
    this.entries.value.forEach { entry ->
        this.host(entry.id)?.let { out[entry.id] = it.info.value }
    }
    return out
}

/** 通过音源宿主换取 URL，并校验响应结构。 */
class RegistryUrlProvider(private val registry: SourceRegistry) : SourceUrlProvider {
    override suspend fun fetch(candidate: Candidate, musicInfo: MusicInfo): FetchedUrl {
        val host = registry.host(candidate.sourceId)
            ?: throw IllegalStateException("音源未加载: ${candidate.sourceId}")
        val type = host.declaration?.sources?.get(candidate.sourceKey)?.type
        val response = host.fetchMusicUrl(
            UrlRequest(
                source = candidate.sourceKey,
                quality = candidate.quality,
                musicInfo = musicInfo.raw,
                type = type,
            ),
        )
        val data = response["data"] as? JsonObject
        val url = (data?.get("url") as? JsonPrimitive)?.contentOrNull
            ?: (response["url"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalStateException("脚本响应缺少 data.url")
        val quality = app.lxmusic.core.source.parseResponseQuality(response, candidate.quality)
        host.markSuccess(System.currentTimeMillis())
        return FetchedUrl(url, quality)
    }
}
