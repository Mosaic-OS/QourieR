package app.mosaicos.qourier.send

import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

/**
 * One QR symbol as a square module grid: `modules[y * dim + x]` is [DARK] or [LIGHT].
 *
 * The values are chosen so the array can be copied straight into an ALPHA_8 bitmap and drawn
 * with a black paint: DARK is fully opaque, LIGHT fully transparent over the white background.
 */
class QrMatrix(val dim: Int, val modules: ByteArray) {
    companion object {
        const val DARK: Byte = -1 // 0xFF
        const val LIGHT: Byte = 0
    }
}

/**
 * Turns a byte frame into a QR module grid. Pure JVM, so the unit tests exercise it directly.
 *
 * Binary safety: QR byte mode is 8-bit clean and ISO-8859-1 is that mode's default charset, so
 * `String(bytes, ISO_8859_1)` round-trips all 256 values. No CHARACTER_SET hint is passed, on
 * purpose -- with the default charset no ECI header is written, which keeps the capacity at
 * exactly [app.mosaicos.qourier.core.QrCapacity.bytes] and lets every frame fill its version.
 *
 * Speed: the version is locked (every frame has the same length, so every code has the same
 * geometry) and the mask pattern is pinned. Any declared mask is valid to a decoder; pinning it
 * skips ZXing's eight-way mask evaluation, which is most of the encode time. At 120 codes a
 * second that is the difference between one encoder thread keeping up and four falling behind.
 */
class QrEncoder(version: Int, private val ecc: ErrorCorrectionLevel) {

    private val hints = mapOf(
        EncodeHintType.QR_VERSION to version,
        EncodeHintType.QR_MASK_PATTERN to PINNED_MASK
    )

    /**
     * @param reuse a module buffer from a previous code to fill instead of allocating; used only
     *   if it has the right size.
     * @throws com.google.zxing.WriterException if [frame] does not fit the locked version.
     */
    fun encode(frame: ByteArray, reuse: ByteArray? = null): QrMatrix {
        val code = Encoder.encode(String(frame, Charsets.ISO_8859_1), ecc, hints)
        val rows = code.matrix.array
        val dim = rows.size
        val out = if (reuse != null && reuse.size == dim * dim) reuse else ByteArray(dim * dim)
        var i = 0
        for (row in rows) {
            for (cell in row) {
                out[i++] = if (cell.toInt() == 1) QrMatrix.DARK else QrMatrix.LIGHT
            }
        }
        return QrMatrix(dim, out)
    }

    private companion object {
        const val PINNED_MASK = 4
    }
}
