package app.lxmusic.core.db

import app.lxmusic.core.download.TaskRecord
import app.lxmusic.core.download.TaskStore
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.Quality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SQLDelight 实现的任务表（大纲 2.2.2）。
 *
 * 落库字段与 [TaskRecord] 一一对应；`segmentStateJson` 承载分段断点，
 * 崩溃/暂停重启后由 `SegmentationCoordinator.restore` 继续续传。
 *
 * // DEVIATION: upsert 使用 `INSERT OR REPLACE`（SQLite 3.18 方言不支持
 * // `ON CONFLICT DO UPDATE`）。任务表无外键、每次写入行完整，语义等价；
 * // 替代验证：SqlDelightTaskStoreTest 覆盖「同 id 二次写入只保留一行且字段为最新值」。
 */
class SqlDelightTaskStore(private val database: LxDatabase) : TaskStore {

    private val queries get() = database.downloadTaskQueries

    override suspend fun upsert(record: TaskRecord) = withContext(Dispatchers.Default) {
        queries.upsert(
            id = record.id,
            state = record.state.name,
            url = record.url,
            urlFetchedAt = record.urlFetchedAt,
            sourceId = record.sourceId,
            targetQuality = record.targetQuality.name,
            actualQuality = record.actualQuality?.name,
            filePath = record.filePath,
            contentUri = record.contentUri,
            totalBytes = record.totalBytes,
            downloadedBytes = record.downloadedBytes,
            segmentStateJson = record.segmentStateJson,
            attemptCount = record.attemptCount.toLong(),
            refreshCount = record.refreshCount.toLong(),
            musicInfoJson = record.musicInfoJson,
            fallbackLogJson = record.fallbackLogJson,
            createdAt = record.createdAt,
            updatedAt = record.updatedAt,
        )
        Unit
    }

    override suspend fun loadAll(): List<TaskRecord> = withContext(Dispatchers.Default) {
        queries.selectAll().executeAsList().map { it.toRecord() }
    }

    override suspend fun load(id: String): TaskRecord? = withContext(Dispatchers.Default) {
        queries.selectById(id).executeAsOneOrNull()?.toRecord()
    }

    suspend fun delete(id: String) = withContext(Dispatchers.Default) {
        queries.deleteById(id)
        Unit
    }

    private fun DownloadTask.toRecord(): TaskRecord = TaskRecord(
        id = id,
        state = runCatching { DownloadState.valueOf(state) }.getOrDefault(DownloadState.QUEUED),
        url = url,
        urlFetchedAt = urlFetchedAt,
        sourceId = sourceId,
        targetQuality = runCatching { Quality.valueOf(targetQuality) }.getOrDefault(Quality.EXHIGH),
        actualQuality = actualQuality?.let { runCatching { Quality.valueOf(it) }.getOrNull() },
        filePath = filePath,
        contentUri = contentUri,
        totalBytes = totalBytes,
        downloadedBytes = downloadedBytes,
        segmentStateJson = segmentStateJson,
        attemptCount = attemptCount.toInt(),
        refreshCount = refreshCount.toInt(),
        musicInfoJson = musicInfoJson,
        fallbackLogJson = fallbackLogJson,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
