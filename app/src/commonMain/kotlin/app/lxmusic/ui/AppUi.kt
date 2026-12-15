package app.lxmusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.Quality
import app.lxmusic.core.source.FallbackMode
import app.lxmusic.core.source.SourceStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppUi(state: AppUiState, actions: AppActions, widthClass: AppWidthClass) {
    val dark = true
    val scheme = if (dark) darkColorScheme(primary = seedColor(state)) else lightColorScheme(primary = seedColor(state))
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it) }
    }

    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val compact = widthClass == AppWidthClass.COMPACT
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                topBar = {
                    TopAppBar(title = { Text(state.screen.title) })
                },
                bottomBar = {
                    if (compact) {
                        NavigationBar {
                            Screen.all.forEach { screen ->
                                NavigationBarItem(
                                    selected = state.screen == screen,
                                    onClick = { actions.selectScreen(screen) },
                                    icon = { Icon(iconOf(screen), contentDescription = screen.title) },
                                    label = { Text(screen.title) },
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                Row(Modifier.fillMaxSize().padding(padding)) {
                    if (!compact) {
                        NavigationRail {
                            Spacer(Modifier.height(8.dp))
                            Screen.all.forEach { screen ->
                                NavigationRailItem(
                                    selected = state.screen == screen,
                                    onClick = { actions.selectScreen(screen) },
                                    icon = { Icon(iconOf(screen), contentDescription = screen.title) },
                                    label = { Text(screen.title) },
                                )
                            }
                        }
                        HorizontalDivider(Modifier.width(1.dp).fillMaxSize())
                    }
                    Box(Modifier.fillMaxSize()) {
                        state.qr?.let { qr -> QrLoginDialog(qr, actions) }
                        when (state.screen) {
                            Screen.QUEUE -> QueuePage(state, actions)
                            Screen.SOURCES -> SourcesPage(state, actions)
                            Screen.NETEASE -> NeteasePage(state, actions, expanded = widthClass == AppWidthClass.EXPANDED)
                            Screen.SETTINGS -> SettingsPage(state, actions)
                        }
                    }
                }
            }
        }
    }
}

private fun iconOf(screen: Screen) = when (screen) {
    Screen.QUEUE -> Icons.Default.Download
    Screen.SOURCES -> Icons.Default.LibraryMusic
    Screen.NETEASE -> Icons.Default.Cloud
    Screen.SETTINGS -> Icons.Default.Settings
}

/** Desktop 从选中项封面派生种子色；无封面时用固定种子（见 README 的 DEVIATION 说明）。 */
private fun seedColor(state: AppUiState): Color {
    val key = state.tasks.firstOrNull()?.title ?: state.settings.defaultQuality.name
    val hue = (key.hashCode().toLong() and 0xFFFFFFFFL) % 360L
    return Color.hsv(hue.toFloat(), 0.55f, 0.75f)
}

private fun stateLabel(state: DownloadState): String = when (state) {
    DownloadState.QUEUED -> "排队"
    DownloadState.PROBING -> "解析中"
    DownloadState.DOWNLOADING -> "下载中"
    DownloadState.PAUSED -> "已暂停"
    DownloadState.VERIFYING_AUDIO -> "校验音频"
    DownloadState.WRITING_TAGS -> "写入标签"
    DownloadState.VERIFYING_TAGS -> "核验标签"
    DownloadState.COMPLETED -> "已完成"
    DownloadState.FAILED -> "失败"
    DownloadState.METADATA_VERIFY_FAILED -> "标签核验失败"
}

@Composable
private fun QueuePage(state: AppUiState, actions: AppActions) {
    if (state.tasks.isEmpty()) {
        EmptyHint("队列为空：从「网易云」选择歌单批量入队，或导入音源脚本后手动添加。")
        return
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(state.tasks, key = { it.id }) { task ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(task.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                buildString {
                                    append(task.artist.ifBlank { "未知艺术家" })
                                    append(" · 目标 ").append(task.targetQuality.label)
                                    task.actualQuality?.let { append(" · 实际 ").append(it.label) }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        AssistChip(onClick = {}, label = { Text(stateLabel(task.state)) })
                    }

                    Spacer(Modifier.height(8.dp))
                    if (task.state == DownloadState.DOWNLOADING || task.state == DownloadState.PROBING) {
                        LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth())
                        Text(
                            buildString {
                                append(task.downloadedText)
                                task.speedText?.let { append(" · ").append(it) }
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }

                    // 降级徽标：非阻塞（H3）
                    task.fallbackBadge?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                    }
                    task.detail?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (task.canPause) OutlinedButton(onClick = { actions.pauseTask(task.id) }) { Text("暂停") }
                        if (task.state == DownloadState.PAUSED) OutlinedButton(onClick = { actions.resumeTask(task.id) }) { Text("继续") }
                        if (task.canRetry) OutlinedButton(onClick = { actions.retryTask(task.id) }) { Text("重试") }
                        if (task.canOpen) {
                            TextButton(onClick = { actions.openFile(task.id) }) { Text("打开文件") }
                            TextButton(onClick = { actions.openFolder(task.id) }) { Text("打开文件夹") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesPage(state: AppUiState, actions: AppActions) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { actions.importSource() }) { Text("导入音源脚本") }
            OutlinedButton(onClick = { actions.reloadSources() }) { Text("重新加载") }
            Spacer(Modifier.weight(1f))
            Text("${state.sources.count { it.enabled }} / ${state.sources.size} 已启用", style = MaterialTheme.typography.labelMedium)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "本应用不内置任何音源脚本，全部内容由你自行导入的脚本提供。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        if (state.sources.isEmpty()) {
            EmptyHint("音源列表为空。请导入 .js 格式的洛雪自定义音源脚本。")
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                items(state.sources, key = { it.id }) { source ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(source.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        listOfNotNull(source.version, source.author).joinToString(" · ").ifBlank { "未声明版本" },
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Switch(checked = source.enabled, onCheckedChange = { actions.toggleSource(source.id, it) })
                            }
                            Spacer(Modifier.height(6.dp))
                            Text("源：${source.declaredSources.ifBlank { "未声明" }}", style = MaterialTheme.typography.bodySmall)
                            Text("音质：${source.declaredQualities.ifBlank { "未声明" }}", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "最近成功：${source.lastSuccessText} · 连续失败 ${source.consecutiveFailures}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            SourceStatusText(source.status, source.detail)
                            Spacer(Modifier.height(6.dp))
                            TextButton(onClick = { actions.removeSource(source.id) }) { Text("移除") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceStatusText(status: SourceStatus, detail: String?) {
    val (label, color) = when (status) {
        SourceStatus.READY -> "就绪" to MaterialTheme.colorScheme.primary
        SourceStatus.LOADING -> "加载中" to MaterialTheme.colorScheme.tertiary
        SourceStatus.ERROR -> "错误" to MaterialTheme.colorScheme.error
        SourceStatus.INCOMPATIBLE -> "不兼容" to MaterialTheme.colorScheme.error
        SourceStatus.DISABLED -> "已禁用" to MaterialTheme.colorScheme.outline
        SourceStatus.IDLE -> "未加载" to MaterialTheme.colorScheme.outline
    }
    Text("状态：$label" + (detail?.let { " — $it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun NeteasePage(state: AppUiState, actions: AppActions, expanded: Boolean) {
    var cookie by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = cookie,
                onValueChange = { cookie = it },
                label = { Text("粘贴 Cookie（MUSIC_U=...; __csrf=...）") },
                supportingText = { Text("浏览器登录 music.163.com → F12 → Application → Cookies 复制", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            Button(onClick = { actions.loginCookie(cookie) }) { Text("登录") }
            OutlinedButton(onClick = { actions.openQrLogin() }) { Text("扫码登录") }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (state.neteaseLoggedIn) "已登录：${state.neteaseAccount ?: "未知账号"}" else "未登录")
            OutlinedButton(onClick = { actions.refreshPlaylists() }, enabled = state.neteaseLoggedIn) { Text("刷新歌单") }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var playlistUrl by remember { mutableStateOf("") }
            OutlinedTextField(
                value = playlistUrl,
                onValueChange = { playlistUrl = it },
                label = { Text("粘贴歌单链接或歌单 ID") },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            OutlinedButton(onClick = { actions.openPlaylistByUrl(playlistUrl) }) { Text("解析并打开") }
        }
        Spacer(Modifier.height(12.dp))

        // 歌单与歌曲两侧内容：宽屏并排，手机竖排（之前手机端不渲染歌曲区，
        // 导致「解析歌单链接」看起来毫无反应）
        val playlistPane: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier) {
                Text("我的歌单", style = MaterialTheme.typography.titleSmall)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(state.playlists, key = { it.id }) { playlist ->
                        Card(
                            onClick = { actions.openPlaylist(playlist.id) },
                            colors = CardDefaults.cardColors(
                                containerColor = if (state.selectedPlaylist == playlist.name) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                Text(playlist.name, style = MaterialTheme.typography.bodyMedium)
                                Text("${playlist.trackCount} 首", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }

        val trackPane: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.selectedPlaylist ?: "歌曲", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Button(onClick = { actions.enqueueSelectedPlaylist() }, enabled = state.tracks.isNotEmpty()) {
                        Text("全部入队")
                    }
                }
                if (state.tracks.isEmpty()) {
                    Text(
                        "点左侧歌单，或把歌单链接/歌单 ID 贴在上面点「解析并打开」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(state.tracks, key = { it.id }) { track ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(track.name, style = MaterialTheme.typography.bodyMedium)
                                Text(track.artists.joinToString("/"), style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = { actions.enqueueTrack(track) }) { Text("下载") }
                        }
                    }
                }
            }
        }

        if (expanded) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                playlistPane(Modifier.weight(0.45f))
                trackPane(Modifier.weight(0.55f))
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                playlistPane(Modifier.weight(0.4f))
                trackPane(Modifier.weight(0.6f))
            }
        }
    }
}

@Composable
private fun QrLoginDialog(qr: QrDialogUi, actions: AppActions) {
    AlertDialog(
        onDismissRequest = { actions.closeQrLogin() },
        title = { Text("扫码登录网易云") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val matrix = qr.matrix
                if (matrix == null) {
                    Text("二维码生成失败，请重试", color = MaterialTheme.colorScheme.error)
                } else {
                    Canvas(
                        Modifier
                            .size(220.dp)
                            .background(Color.White),
                    ) {
                        val cell = size.minDimension / matrix.size
                        for (y in 0 until matrix.size) {
                            for (x in 0 until matrix.size) {
                                if (matrix.isDark(x, y)) {
                                    drawRect(
                                        color = Color.Black,
                                        topLeft = Offset(x * cell, y * cell),
                                        size = Size(cell, cell),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    qr.status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (qr.expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        confirmButton = {
            Button(onClick = { actions.refreshQr() }) {
                Text(if (qr.expired) "刷新二维码" else "重新获取")
            }
        },
        dismissButton = {
            TextButton(onClick = { actions.closeQrLogin() }) { Text("关闭") }
        },
    )
}

@Composable
private fun SettingsPage(state: AppUiState, actions: AppActions) {
    var qualityMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        SettingRow("默认音质") {
            Box {
                OutlinedButton(onClick = { qualityMenu = true }) { Text(state.settings.defaultQuality.label) }
                DropdownMenu(expanded = qualityMenu, onDismissRequest = { qualityMenu = false }) {
                    Quality.entries.forEach { q ->
                        DropdownMenuItem(text = { Text("${q.label}（${q.lxName}）") }, onClick = {
                            qualityMenu = false
                            actions.setQuality(q)
                        })
                    }
                }
            }
        }
        HorizontalDivider()
        SettingBlock("回退模式") {
            FallbackMode.entries.forEach { mode ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = state.settings.fallbackMode == mode, onClick = { actions.setFallbackMode(mode) })
                    Text(
                        when (mode) {
                            FallbackMode.QUALITY_FIRST -> "音质优先：先把目标音质在所有音源试完再降档"
                            FallbackMode.SOURCE_FIRST -> "音源优先：单源内降档，全档失败再换源"
                        },
                    )
                }
            }
        }
        HorizontalDivider()
        SettingBlock("并发") {
            Text("歌曲级并发：${state.settings.songConcurrency}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3, 4).forEach { n ->
                    OutlinedButton(onClick = { actions.setSongConcurrency(n) }) { Text("$n") }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("单曲分块并发：${state.settings.chunkConcurrency}")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(2, 4, 6, 8).forEach { n ->
                    OutlinedButton(onClick = { actions.setChunkConcurrency(n) }) { Text("$n") }
                }
            }
        }
        HorizontalDivider()
        SettingBlock("下载目录") {
            Text(state.settings.downloadDir.ifBlank { "系统默认 Downloads" }, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { actions.chooseDownloadDir() }) { Text("选择目录") }
        }
        HorizontalDivider()
        SettingBlock("命名模板") {
            var template by remember(state.settings.namingTemplate) { mutableStateOf(state.settings.namingTemplate) }
            OutlinedTextField(
                value = template,
                onValueChange = {
                    template = it
                    actions.setNamingTemplate(it)
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("{artist}/{album}/{title} [{quality}]") },
            )
        }
        HorizontalDivider()
        SettingRow("标签兼容模式") {
            Switch(
                checked = state.settings.compatibilityMode,
                onCheckedChange = { actions.setCompatibilityMode(it) },
            )
        }
        Text(
            "标准模式：MP3 多值 TPE1 / FLAC 重复 ARTIST 字段；兼容模式：单字段 `; ` 拼接（仅老旧播放器需要）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SettingRow(label: String, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        content()
    }
}

@Composable
private fun SettingBlock(label: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
