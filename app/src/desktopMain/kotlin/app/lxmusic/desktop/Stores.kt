package app.lxmusic.desktop

import app.lxmusic.core.source.SourceEntry
import app.lxmusic.core.source.SourceStore
import app.lxmusic.ui.SettingsUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/** 音源列表落盘（纯用户数据，应用不内置脚本）。 */
class JsonSourceStore(private val file: File) : SourceStore {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    override suspend fun load(): List<SourceEntry> = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext emptyList()
        runCatching { json.decodeFromString<List<SourceEntry>>(file.readText()) }.getOrDefault(emptyList())
    }

    override suspend fun save(entries: List<SourceEntry>) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(entries))
    }
}

class SettingsStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): SettingsUi {
        if (!file.exists()) return SettingsUi()
        return runCatching { json.decodeFromString<SettingsUi>(file.readText()) }.getOrDefault(SettingsUi())
    }

    fun save(settings: SettingsUi) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(settings))
        }
    }
}

/** 应用数据目录（Windows: %APPDATA%/LXMusicDownloader）。 */
fun appDataDir(): File {
    val base = System.getenv("APPDATA") ?: System.getProperty("user.home")
    return File(base, "LXMusicDownloader").also { it.mkdirs() }
}

/** 默认下载目录：系统 Downloads。 */
fun defaultDownloadDir(): File {
    val home = System.getProperty("user.home")
    val downloads = File(home, "Downloads")
    return if (downloads.exists()) downloads else File(home)
}
