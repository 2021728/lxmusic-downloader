package app.lxmusic.core.netease

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaylistUrlTest {

    @Test
    fun parsesCommonShareLinks() {
        assertEquals(3778678L, PlaylistUrl.parse("https://music.163.com/#/playlist?id=3778678"))
        assertEquals(3778678L, PlaylistUrl.parse("https://music.163.com/playlist?id=3778678&userid=1"))
        assertEquals(3778678L, PlaylistUrl.parse("https://y.music.163.com/m/playlist?id=3778678"))
        assertEquals(24381616L, PlaylistUrl.parse("https://music.163.com/playlist/24381616"))
        assertEquals(3778678L, PlaylistUrl.parse("3778678"))
    }

    @Test
    fun toleratesWhitespaceAndHtmlEscapes() {
        assertEquals(3778678L, PlaylistUrl.parse("  https://music.163.com/#/playlist?id=3778678  "))
        assertEquals(3778678L, PlaylistUrl.parse("https://music.163.com/playlist?userid=1&amp;id=3778678"))
    }

    @Test
    fun rejectsInvalidInput() {
        assertNull(PlaylistUrl.parse(null))
        assertNull(PlaylistUrl.parse(""))
        assertNull(PlaylistUrl.parse("https://music.163.com/song?id=186016"))
        assertNull(PlaylistUrl.parse("12"))
        assertNull(PlaylistUrl.parse("abc"))
    }
}

class QrCodeTest {

    @Test
    fun encodesLoginUrlIntoSquareMatrix() {
        val matrix = encodeQr("https://music.163.com/login?codekey=abc123", 256)
        assertNotNull(matrix, "二维码编码失败")
        assertEquals(matrix.size * matrix.size, matrix.cells.size)
        val dark = matrix.cells.count { it }
        val light = matrix.cells.size - dark
        assertTrue(dark > 0 && light > 0, "矩阵应同时有黑白像素")
        assertTrue(dark < matrix.cells.size / 2, "二维码暗块通常少于一半: dark=$dark/${matrix.cells.size}")
    }

    @Test
    fun blankContentReturnsNull() {
        assertNull(encodeQr("", 128))
        assertNull(encodeQr("   ", 128))
    }
}
