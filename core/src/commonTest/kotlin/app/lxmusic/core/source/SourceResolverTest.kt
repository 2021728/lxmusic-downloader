package app.lxmusic.core.source

import app.lxmusic.core.model.Quality
import app.lxmusic.core.model.ScriptDeclaration
import app.lxmusic.core.model.ScriptSourceDeclaration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun decl(sourceKey: String, qualities: List<String>) = ScriptDeclaration(
    sources = mapOf(
        sourceKey to ScriptSourceDeclaration(
            key = sourceKey,
            name = sourceKey,
            type = "music",
            actions = listOf("musicUrl"),
            qualities = qualities,
        ),
    ),
    qualities = qualities.toSet(),
    actions = listOf("musicUrl"),
)

private class FakeSource(override val id: String, override val declaration: ScriptDeclaration?) : DeclaredSource

class SourceResolverTest {

    private fun resolver(vararg sources: DeclaredSource) = SourceResolver { sources.toList() }

    @Test
    fun qualityFirstModeWalksAllSourcesPerQuality() {
        val sut = resolver(
            FakeSource("s1", decl("wy", listOf("128k", "320k"))),
            FakeSource("s2", decl("wy", listOf("128k", "320k"))),
        )

        val order = sut.candidates("wy", Quality.EXHIGH, FallbackMode.QUALITY_FIRST)
        assertEquals(
            listOf("s1/wy@320k", "s2/wy@320k", "s1/wy@128k", "s2/wy@128k"),
            order.map { it.toString() },
            "模式 A：先把目标音质在所有音源试完，再降档",
        )
    }

    @Test
    fun sourceFirstModeWalksAllQualitiesPerSource() {
        val sut = resolver(
            FakeSource("s1", decl("wy", listOf("128k", "320k", "flac"))),
            FakeSource("s2", decl("wy", listOf("128k", "320k", "flac"))),
        )

        val order = sut.candidates("wy", Quality.LOSSLESS, FallbackMode.SOURCE_FIRST)
        assertEquals(
            listOf(
                "s1/wy@flac", "s1/wy@320k", "s1/wy@128k",
                "s2/wy@flac", "s2/wy@320k", "s2/wy@128k",
            ),
            order.map { it.toString() },
            "模式 B：单源内降档，全档失败再换源",
        )
    }

    @Test
    fun onlyDeclaredQualitiesAreCandidates() {
        val sut = resolver(FakeSource("s1", decl("wy", listOf("128k", "320k"))))
        val order = sut.candidates("wy", Quality.HIRES, FallbackMode.QUALITY_FIRST)
        assertTrue(order.none { it.quality == Quality.LOSSLESS || it.quality == Quality.HIRES })
        assertEquals(listOf("s1/wy@320k", "s1/wy@128k"), order.map { it.toString() })
    }

    @Test
    fun songSourceMustMatchDeclaredKey() {
        val sut = resolver(
            FakeSource("s1", decl("kg", listOf("320k"))),
            FakeSource("s2", decl("wy", listOf("320k"))),
        )
        val order = sut.candidates("wy", Quality.EXHIGH, FallbackMode.QUALITY_FIRST)
        assertEquals(listOf("s2/wy@320k"), order.map { it.toString() })
    }

    @Test
    fun unsupportedTargetIsDetectedAtEnqueueTime() {
        val sut = resolver(FakeSource("s1", decl("wy", listOf("128k", "320k"))))
        assertTrue(sut.targetSupported("wy", Quality.EXHIGH))
        assertFalse(sut.targetSupported("wy", Quality.LOSSLESS), "没有音源声明 flac 时入队即应提示（C7）")
    }

    @Test
    fun qualityMappingFollowsSpecTable() {
        assertEquals(Quality.STANDARD, Quality.fromLx("128k"))
        assertEquals(Quality.HIGHER, Quality.fromLx("192k"))
        assertEquals(Quality.EXHIGH, Quality.fromLx("320k"))
        assertEquals(Quality.LOSSLESS, Quality.fromLx("flac"))
        assertEquals(Quality.HIRES, Quality.fromLx("flac24bit"))
        assertEquals("standard", Quality.STANDARD.level)
        assertEquals("exhigh", Quality.EXHIGH.level)
    }

    @Test
    fun onlyLosslessAndHiresCarryFlacEncoding() {
        // 陷阱 1 / D6
        Quality.entries.forEach { q ->
            val expected = q == Quality.LOSSLESS || q == Quality.HIRES
            assertEquals(expected, q.isFlacEncoded, "${q.lxName} 的 flac 编码标记不正确")
        }
    }
}
