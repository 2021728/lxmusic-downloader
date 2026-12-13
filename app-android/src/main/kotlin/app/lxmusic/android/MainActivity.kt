package app.lxmusic.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import app.lxmusic.ui.AppActions
import app.lxmusic.ui.AppUi
import app.lxmusic.ui.AppWidthClass

class MainActivity : ComponentActivity() {

    private lateinit var controller: AndroidAppController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = AndroidAppController(applicationContext)

        setContent {
            val state by controller.state.collectAsState()
            val configuration = LocalConfiguration.current
            val widthClass = when {
                configuration.screenWidthDp < 600 -> AppWidthClass.COMPACT
                configuration.screenWidthDp < 840 -> AppWidthClass.MEDIUM
                else -> AppWidthClass.EXPANDED
            }

            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    val text = runCatching {
                        contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    }.getOrNull()
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "source.js"
                    if (text != null) controller.importSourceText(text, name)
                }
            }

            val actions = object : AppActions by controller {
                override fun importSource() {
                    picker.launch(arrayOf("application/javascript", "text/javascript", "text/plain", "*/*"))
                }
            }

            AppUi(state = state, actions = actions, widthClass = widthClass)
        }
    }
}
