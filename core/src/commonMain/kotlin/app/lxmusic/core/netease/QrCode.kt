package app.lxmusic.core.netease

/**
 * 二维码矩阵（平台无关），由 UI 直接绘制，避免在共享代码里依赖 Bitmap / BufferedImage。
 */
data class QrMatrix(val size: Int, val cells: BooleanArray) {
    fun isDark(x: Int, y: Int): Boolean = cells[y * size + x]

    override fun equals(other: Any?): Boolean =
        other is QrMatrix && other.size == size && other.cells.contentEquals(cells)

    override fun hashCode(): Int = 31 * size + cells.contentHashCode()
}

/** 生成二维码像素矩阵；内容非法或编码失败返回 null。 */
expect fun encodeQr(content: String, size: Int = 512): QrMatrix?
