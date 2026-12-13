package app.lxmusic.core.db

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.lxmusic.core.download.TaskStore
import java.io.File

/**
 * 桌面端建库：SQLite 文件放在应用数据目录，首次运行建表。
 * 已有库时依赖 SQLDelight 的 schema 版本做迁移。
 */
fun createDesktopTaskStore(databaseFile: File): TaskStore {
    databaseFile.parentFile?.mkdirs()
    val fresh = !databaseFile.exists() || databaseFile.length() == 0L
    val driver: SqlDriver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.absolutePath}")
    if (fresh) {
        LxDatabase.Schema.create(driver)
    }
    return SqlDelightTaskStore(LxDatabase(driver))
}
