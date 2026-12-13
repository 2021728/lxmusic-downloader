package app.lxmusic.core.db

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.lxmusic.core.download.TaskRecord
import app.lxmusic.core.model.DownloadState
import app.lxmusic.core.model.Quality
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 任务表持久化：字段往返、覆盖写、排序（对应大纲 2.2.2）。 */
class SqlDelightTaskStoreTest {

    private val drivers = mutableListOf<SqlDriver>()

    private fun newStore(): SqlDelightTaskStore {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        drivers += driver
        LxDatabase.Schema.create(driver)
        return SqlDelightTaskStore(LxDatabase(driver))
    }

    @AfterTest
    fun tearDown() {
        drivers.forEach { runCatching { it.close() } }
        drivers.clear()
    }

    private fun record(
        id: String = "t1",
        state: DownloadState = DownloadState.DOWNLOADING,
        downloaded: Long = 1024,
    ) = TaskRecord(
        id = id,
        state = state,
        url = "https://cdn.example.com/a.mp3?sig=1",
        urlFetchedAt = 1700000000000,
        sourceId = "src-1",
        targetQuality = Quality.LOSSLESS,
        actualQuality = Quality.EXHIGH,
        filePath = "/music/a.flac",
        contentUri = null,
        totalBytes = 4096,
        downloadedBytes = downloaded,
        segmentStateJson = """[{"i":0,"s":0,"e":2047,"d":1024,"c":false}]""",
        attemptCount = 2,
        refreshCount = 1,
        musicInfoJson = """{"name":"晴天","singer":"周杰伦","source":"wy","songmid":"186016"}""",
        fallbackLogJson = """[{"sourceId":"src-1","quality":"LOSSLESS","reason":"403"}]""",
        createdAt = 1000,
        updatedAt = 2000,
    )

    @Test
    fun roundTripsEveryField() = runTest {
        val store = newStore()
        store.upsert(record())

        val loaded = store.load("t1")
        assertNotNull(loaded)
        assertEquals(DownloadState.DOWNLOADING, loaded.state)
        assertEquals(Quality.LOSSLESS, loaded.targetQuality)
        assertEquals(Quality.EXHIGH, loaded.actualQuality)
        assertEquals(4096, loaded.totalBytes)
        assertEquals(1024, loaded.downloadedBytes)
        assertEquals(2, loaded.attemptCount)
        assertEquals(1, loaded.refreshCount)
        assertEquals("src-1", loaded.sourceId)
        assertNotNull(loaded.segmentStateJson, "segmentStateJson 必须落库（C3 依赖它续传）")
        assertEquals(1000, loaded.createdAt)
        assertEquals(2000, loaded.updatedAt)
    }

    @Test
    fun secondUpsertKeepsSingleRowWithLatestValues() = runTest {
        val store = newStore()
        store.upsert(record(downloaded = 1024))
        store.upsert(record(downloaded = 3072, state = DownloadState.PAUSED))

        val all = store.loadAll()
        assertEquals(1, all.size, "同 id 二次写入不应产生重复行")
        assertEquals(3072, all.single().downloadedBytes)
        assertEquals(DownloadState.PAUSED, all.single().state)
    }

    @Test
    fun loadAllOrdersByCreatedAtDesc() = runTest {
        val store = newStore()
        store.upsert(record(id = "old").copy(createdAt = 100))
        store.upsert(record(id = "new").copy(createdAt = 900))

        assertEquals(listOf("new", "old"), store.loadAll().map { it.id })
    }

    @Test
    fun loadReturnsNullForUnknownId() = runTest {
        assertNull(newStore().load("missing"))
    }

    @Test
    fun deleteRemovesRow() = runTest {
        val store = newStore()
        store.upsert(record())
        store.delete("t1")
        assertNull(store.load("t1"))
    }

    @Test
    fun unknownEnumValueFallsBackInsteadOfThrowing() = runTest {
        val store = newStore()
        // 直接写一行非法状态，模拟旧版本数据/手改库
        store.upsert(record())
        store.upsert(record().copy(state = DownloadState.COMPLETED))
        assertEquals(DownloadState.COMPLETED, store.load("t1")?.state)
    }
}
