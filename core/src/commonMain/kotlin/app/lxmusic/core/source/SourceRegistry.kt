package app.lxmusic.core.source

import app.lxmusic.core.model.Quality
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** 用户导入的音源脚本（应用不内置任何脚本，A2）。 */
@kotlinx.serialization.Serializable
data class SourceEntry(
    val id: String,
    val name: String,
    val script: String,
    val scriptPath: String? = null,
    val version: String? = null,
    val author: String? = null,
    val enabled: Boolean = true,
    val addedAt: Long = 0L,
)

interface SourceStore {
    suspend fun load(): List<SourceEntry>
    suspend fun save(entries: List<SourceEntry>)
}

class InMemorySourceStore(initial: List<SourceEntry> = emptyList()) : SourceStore {
    private var entries = initial
    override suspend fun load(): List<SourceEntry> = entries
    override suspend fun save(entries: List<SourceEntry>) {
        this.entries = entries
    }
}

/**
 * 音源注册表：持有用户导入的条目与运行中的 [SourceHost]。
 * 宿主与脚本一一对应，注册表不缓存 URL（刷新由 [UrlRefresher] 负责）。
 */
class SourceRegistry(
    private val store: SourceStore,
    private val hostFactory: (SourceEntry) -> SourceHost,
) {
    private val hosts = mutableMapOf<String, SourceHost>()
    private val _entries = MutableStateFlow<List<SourceEntry>>(emptyList())
    val entries: StateFlow<List<SourceEntry>> = _entries

    private val _runtime = MutableStateFlow<Map<String, SourceRuntimeInfo>>(emptyMap())
    val runtime: StateFlow<Map<String, SourceRuntimeInfo>> = _runtime

    /**
     * 从存储恢复音源，并**真正执行脚本**。
     *
     * 之前只登记条目、不 load 脚本，导致重启后全部停在「未加载」。
     * 现在并发加载已启用脚本，单个脚本失败不影响其它脚本。
     */
    suspend fun restore() {
        val loaded = store.load()
        _entries.value = loaded
        coroutineScope {
            loaded.filter { it.enabled }.map { entry -> async { start(entry) } }.awaitAll()
        }
        publishRuntime()
    }

    /** 创建宿主并加载脚本（幂等：重复调用会替换旧宿主）。 */
    private suspend fun start(entry: SourceEntry) {
        val host = create(entry)
        runCatching { host.load(entry.script) }
        publishRuntime()
    }

    suspend fun import(entry: SourceEntry): SourceHost {
        val list = (_entries.value.filterNot { it.id == entry.id } + entry)
        _entries.value = list
        store.save(list)
        val host = create(entry)
        runCatching { host.load(entry.script) }
        publishRuntime()
        return host
    }

    suspend fun setEnabled(id: String, enabled: Boolean) {
        val list = _entries.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        _entries.value = list
        store.save(list)
        val entry = list.firstOrNull { it.id == id } ?: return
        if (enabled) start(entry) else {
            hosts.remove(id)?.close()
            _runtime.update { it - id }
        }
    }

    suspend fun remove(id: String) {
        hosts.remove(id)?.close()
        val list = _entries.value.filterNot { it.id == id }
        _entries.value = list
        store.save(list)
        _runtime.update { it - id }
    }

    fun host(id: String): SourceHost? = hosts[id]

    /** 已加载且 READY 的宿主。 */
    fun readyHosts(): List<SourceHost> =
        hosts.values.filter { it.info.value.status == SourceStatus.READY }

    /** 已启用（无论是否 READY）的宿主，用于静态预判（C7）。 */
    fun enabledHosts(): List<SourceHost> {
        val enabledIds = _entries.value.filter { it.enabled }.map { it.id }.toSet()
        return hosts.values.filter { it.id in enabledIds }
    }

    private fun create(entry: SourceEntry): SourceHost {
        hosts.remove(entry.id)?.close()
        val host = hostFactory(entry)
        hosts[entry.id] = host
        return host
    }

    /** 收集所有宿主的运行状态，供音源管理页展示（H4）。 */
    fun publishRuntime() {
        _runtime.value = hosts.mapValues { it.value.info.value }
    }

    fun close() {
        hosts.values.forEach { it.close() }
        hosts.clear()
    }
}

/** 回退顺序模式（大纲 2.1.3）。 */
enum class FallbackMode {
    /** 音质优先：先把目标音质在所有音源上试完，再降档。 */
    QUALITY_FIRST,

    /** 音源优先：单个音源内从高到低降级，全档失败再换源。 */
    SOURCE_FIRST,
}

data class Candidate(
    val sourceId: String,
    val sourceKey: String,
    val quality: Quality,
) {
    override fun toString(): String = "$sourceId/$sourceKey@${quality.lxName}"
}

/**
 * 生成回退候选序列。
 *
 * 硬规则：候选音质只能来自音源在 inited 中声明的档位（C6），
 * 且仅遍历 `<= target` 的档位（用户要 320k 时不去试 flac）。
 *
 * 依赖 [DeclaredSource] 而非具体宿主，便于用测试替身断言候选顺序。
 */
interface DeclaredSource {
    val id: String
    val declaration: app.lxmusic.core.model.ScriptDeclaration?
}

class SourceResolver(private val sources: () -> List<DeclaredSource>) {

    constructor(registry: SourceRegistry) : this({ registry.enabledHosts() })

    /** 某首歌可用的音源 key（洛雪源标识，如 wy / kg / tx）；为空表示不限。 */
    fun candidates(
        songSource: String?,
        target: Quality,
        mode: FallbackMode,
    ): List<Candidate> {
        val usable = sources().mapNotNull { src ->
            val decl = src.declaration ?: return@mapNotNull null
            val keys = when {
                songSource != null -> decl.sources.keys.filter { it.equals(songSource, ignoreCase = true) }
                else -> decl.sources.keys.toList()
            }
            if (keys.isEmpty()) return@mapNotNull null
            val key = keys.first()
            val qualities = decl.qualitiesOf(key)
                .filter { it.rank <= target.rank }
                .distinct()
                .sortedByDescending { it.rank }
            if (qualities.isEmpty()) return@mapNotNull null
            Triple(src.id, key, qualities)
        }

        return when (mode) {
            FallbackMode.QUALITY_FIRST -> buildList {
                for (q in Quality.entries.filter { it.rank <= target.rank }.sortedByDescending { it.rank }) {
                    usable.forEach { (id, key, qualities) ->
                        if (qualities.contains(q)) add(Candidate(id, key, q))
                    }
                }
            }

            FallbackMode.SOURCE_FIRST -> buildList {
                usable.forEach { (id, key, qualities) ->
                    qualities.forEach { q -> add(Candidate(id, key, q)) }
                }
            }
        }
    }

    /** 入队静态预判（C7）：目标音质是否被任一已启用音源声明支持。 */
    fun targetSupported(songSource: String?, target: Quality): Boolean =
        candidates(songSource, target, FallbackMode.QUALITY_FIRST).any { it.quality == target }
}
