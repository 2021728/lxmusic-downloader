package app.lxmusic.core.netease

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

actual fun encodeQr(content: String, size: Int): QrMatrix? = runCatching {
    if (content.isBlank()) return null
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.MARGIN to 1,
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
    val w = matrix.width
    val h = matrix.height
    val cells = BooleanArray(w * h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            cells[y * w + x] = matrix.get(x, y)
        }
    }
    QrMatrix(w, cells)
}.getOrNull()
