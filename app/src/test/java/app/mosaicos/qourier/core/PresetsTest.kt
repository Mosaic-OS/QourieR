package app.mosaicos.qourier.core

import app.mosaicos.qourier.send.QrEncoder
import app.mosaicos.qourier.send.QrMatrix
import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

class PresetsTest {

    @Test
    fun `capacity table matches the QR spec`() {
        // Byte-mode capacities from ISO/IEC 18004 Table 7.
        assertEquals(2953, QrCapacity.bytes(40, ErrorCorrectionLevel.L))
        assertEquals(1465, QrCapacity.bytes(27, ErrorCorrectionLevel.L))
        assertEquals(666, QrCapacity.bytes(20, ErrorCorrectionLevel.M))
        assertEquals(17, QrCapacity.bytes(1, ErrorCorrectionLevel.L))
        assertEquals(177, QrCapacity.modules(40))
    }

    @Test
    fun `every preset fills its QR version exactly`() {
        val rnd = Random(1)
        for (preset in Presets.ALL) {
            val encoder = QrEncoder(preset.qrVersion, preset.ecc)

            val code = encoder.encode(ByteArray(preset.frameLength) { rnd.nextInt(256).toByte() })
            assertEquals("${preset.id}: geometry", preset.modules, code.dim)
            assertEquals(code.dim * code.dim, code.modules.size)
            assertTrue(code.modules.all { it == QrMatrix.DARK || it == QrMatrix.LIGHT })

            // One more byte must not fit: the frame really is using the whole version.
            try {
                encoder.encode(ByteArray(preset.frameLength + 1))
                fail("${preset.id}: ${preset.frameLength + 1} bytes should not fit V${preset.qrVersion}")
            } catch (_: WriterException) {
                // expected
            }
        }
    }

    @Test
    fun `a header frame encodes at the same version as data frames`() {
        for (preset in Presets.ALL) {
            val frame = ByteArray(preset.frameLength)
            FrameCodec.writeHeaderFrame(
                out = frame,
                streamId = 1,
                blockCount = 10,
                payloadSize = 1000,
                payloadCrc32 = 0,
                blockSize = preset.blockSize,
                flags = 0,
                originalSize = 1000,
                nameBytes = "a fairly long file name, with spaces.tar.gz".toByteArray()
            )
            val code = QrEncoder(preset.qrVersion, preset.ecc).encode(frame)
            assertEquals(preset.modules, code.dim)
        }
    }

    @Test
    fun `encoder reuses a buffer of the right size`() {
        val preset = Presets.TURBO
        val encoder = QrEncoder(preset.qrVersion, preset.ecc)
        val first = encoder.encode(ByteArray(preset.frameLength))
        val second = encoder.encode(ByteArray(preset.frameLength) { 7 }, reuse = first.modules)
        assertTrue(second.modules === first.modules)
    }

    @Test
    fun `each code is held for at least two refreshes`() {
        assertEquals(2, Preset.holdFor(60f, 60))
        assertEquals(2, Preset.holdFor(120f, 60))
        assertEquals(2, Preset.holdFor(90f, 60))
        assertEquals(3, Preset.holdFor(144f, 60))
        assertEquals(4, Preset.holdFor(60f, 15))
        assertEquals(8, Preset.holdFor(120f, 15))
        // Measured rates jitter around the nominal one.
        assertEquals(2, Preset.holdFor(60.02f, 30))
        assertEquals(2, Preset.holdFor(59.94f, 30))
        assertEquals(2, Preset.holdFor(0f, 30))
    }

    @Test
    fun `code rate follows the screen`() {
        assertEquals(60f, Presets.TURBO.codeFpsOn(120f), 0.01f)
        assertEquals(30f, Presets.TURBO.codeFpsOn(60f), 0.01f)
        assertEquals(30f, Presets.BALANCED.codeFpsOn(120f), 0.01f)
        assertEquals(15f, Presets.SAFE.codeFpsOn(60f), 0.01f)
        assertEquals(2.0 * 60 * Presets.TURBO.blockSize, Presets.TURBO.rawBytesPerSecond(120f), 1.0)
    }
}
