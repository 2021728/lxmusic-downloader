package app.lxmusic.desktop

import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.lxmusic.ui.AppUi
import app.lxmusic.ui.AppWidthClass

fun main(args: Array<String>) {
    // 自检模式：不弹窗，验证 JRE/classpath/QuickJS 原生库是否可用（打包排障用）
    if (args.contains("--selftest")) {
        println("selftest: java=${System.getProperty("java.version")} os=${System.getProperty("os.name")}")
        println(
            "selftest: quickjs=" + runCatching { Class.forName("com.dokar.quickjs.QuickJs").name }
                .getOrElse { "缺失: $it" },
        )
        println("selftest: sqlite=" + runCatching { Class.forName("org.sqlite.JDBC").name }
            .getOrElse { "缺失: $it" })
        println("selftest: ok")
        return
    }
    app()
}

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
private fun app() = application {
    val controller = remember { AppController() }
    val windowState = rememberWindowState(width = 1200.dp, height = 820.dp)

    Window(
        onCloseRequest = ::exitApplication,
        title = "洛雪音源音乐下载器",
        state = windowState,
    ) {
        val sizeClass = calculateWindowSizeClass()
        val widthClass = when (sizeClass.widthSizeClass) {
            WindowWidthSizeClass.Compact -> AppWidthClass.COMPACT
            WindowWidthSizeClass.Medium -> AppWidthClass.MEDIUM
            else -> AppWidthClass.EXPANDED
        }
        val state by controller.state.collectAsState()
        AppUi(state = state, actions = controller, widthClass = widthClass)

        // 自检钩子：-Dlxmusic.screenshot=<path> 时把窗口置顶截屏（用于无人值守 UI 验收）
        // -Dlxmusic.debugQr=1 时自动拉起扫码登录框（同样只用于验收）
        androidx.compose.runtime.LaunchedEffect(Unit) {
            if (System.getProperty("lxmusic.debugQr") != null) {
                controller.openQrLogin()
            }
            val path = System.getProperty("lxmusic.screenshot") ?: return@LaunchedEffect
            window.isAlwaysOnTop = true
            window.toFront()
            window.requestFocus()
            kotlinx.coroutines.delay(2000)
            runCatching {
                val location = window.locationOnScreen
                val size = window.size
                val image = java.awt.Robot().createScreenCapture(
                    java.awt.Rectangle(location.x, location.y, size.width, size.height),
                )
                javax.imageio.ImageIO.write(image, "png", java.io.File(path))
            }
            window.isAlwaysOnTop = false
        }
    }
}
