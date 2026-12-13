package app.lxmusic.core.source

import app.lxmusic.core.download.desktopHttpClient
import app.lxmusic.core.platform.JvmCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实社区音源脚本的加载回归（B5）。
 *
 * 样本是第三方脚本，不入库；把脚本放进 `-Dlx.scripts.dir=<目录>` 指向的位置即可，
 * 目录不存在时整组跳过。
 */
class CommunitySourceScriptTest {

    private companion object {
        val DEFAULT_SCRIPTS = listOf(
            "default.js",
            "stellarwave-v4.0.1.js",
            "Xinglan.aggregate.sound.sourcesv3.1.2.js",
            "洛雪音乐自定义音源-基于GD音乐台-v1.0.0.js",
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val scriptDir: File by lazy {
        File(System.getProperty("lx.scripts.dir") ?: (System.getProperty("user.home") + "/Downloads"))
    }

    @AfterTest
    fun tearDown() = scope.cancel()

    /** 只断言明确给的洛雪格式脚本；目录里其它文件（如 QueMusic 插件）不参与断言。 */
    private fun scripts(): List<File> {
        val explicit = System.getProperty("lx.scripts")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        val names = explicit ?: DEFAULT_SCRIPTS
        return names.map { File(scriptDir, it) }.filter { it.isFile }
    }

    @Test
    fun everyCommunityScriptReachesReady() = runBlocking {
        val files = scripts()
        if (files.isEmpty()) {
            println("[skip] 未找到音源脚本目录: ${scriptDir.absolutePath}")
            return@runBlocking
        }

        val failures = mutableListOf<String>()
        files.forEach { file ->
            val host = SourceHost(
                id = file.name,
                displayName = file.nameWithoutExtension,
                env = LxEnv.MOBILE,
                client = desktopHttpClient(),
                utils = JvmCrypto(),
                scope = scope,
                initTimeoutMillis = 20_000,
                logger = { line -> println("    $line") },
            )
            try {
                val declaration = host.load(file.readText())
                val info = host.info.value
                println("[${file.name}] status=${info.status} sources=${declaration.sources.keys} detail=${info.statusDetail}")
                if (info.status != SourceStatus.READY) {
                    failures += "${file.name}: ${info.status} — ${info.statusDetail}"
                } else {
                    assertTrue(declaration.sources.isNotEmpty(), "${file.name} 未声明任何音源")
                    declaration.sources.values.forEach { assertTrue(it.qualities.isNotEmpty(), "${file.name}/${it.key} 未声明音质") }
                }
            } catch (t: Throwable) {
                failures += "${file.name}: 异常 ${t.message}"
            } finally {
                host.close()
            }
        }

        assertTrue(failures.isEmpty(), "以下脚本未能就绪:\n" + failures.joinToString("\n"))
    }

    @Test
    fun consoleAndTimersAreAvailable() = runBlocking {
        val host = SourceHost(
            id = "runtime",
            displayName = "runtime",
            env = LxEnv.DESKTOP,
            client = desktopHttpClient(),
            utils = JvmCrypto(),
            scope = scope,
            logger = { },
        )
        host.load(
            """
            console.log('hello', { a: 1 });
            const b = Buffer.from('5L2g5aW9', 'base64');
            if (b.toString('utf-8') !== '你好') throw new Error('Buffer 解码错误');
            if (!Buffer.isBuffer(b)) throw new Error('isBuffer 失败');
            let ticks = 0;
            const id = setInterval(() => { ticks++; if (ticks >= 3) clearInterval(id); }, 5);
            setTimeout(() => {
              lx.send(lx.EVENT_NAMES.inited, {
                sources: { wy: { name: 'wy', type: 'music', actions: ['musicUrl'], qualitys: ['320k'], ticks: ticks } },
                qualitys: ['320k'], actions: ['musicUrl']
              });
            }, 200);
            """.trimIndent(),
        )
        assertEquals(SourceStatus.READY, host.info.value.status, host.info.value.statusDetail.orEmpty())
        host.close()
    }
}
