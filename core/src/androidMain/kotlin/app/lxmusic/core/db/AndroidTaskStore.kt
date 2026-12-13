package app.lxmusic.core.db

import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.lxmusic.core.download.TaskStore

/** Android 建库：走系统 SQLite，库文件在应用私有目录，无需存储权限。 */
fun createAndroidTaskStore(context: Context): TaskStore {
    val driver = AndroidSqliteDriver(LxDatabase.Schema, context, "lxmusic.db")
    return SqlDelightTaskStore(LxDatabase(driver))
}
