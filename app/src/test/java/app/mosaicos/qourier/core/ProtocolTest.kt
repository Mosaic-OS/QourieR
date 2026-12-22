package app.mosaicos.qourier.core

import app.mosaicos.qourier.core.raptorq.RaptorQEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The wire format: frames as they travel inside each QR code. */
class ProtocolTest {

    @Test
    fun `data frames round trip through the codec`() {
        val data = Random(5).nextBytes(20_000)
        val blockSize = 512
        val encoder = RaptorQEncoder(data, blockSize)
        val buffer = ByteArray(Protocol.frameLength(blockSize))

        for (esi in listOf(0, 7, encoder.sourceSymbols, encoder.sourceSymbols + 42)) {
            FrameCodec.writeDataFrame(buffer, 0xBEEF, encoder.sourceSymbols, esi, encoder)
            val parsed = FrameCodec.parse(buffer.copyOf())
            assertTrue(parsed is Frame.Data)
            parsed as Frame.Data
            assertEquals(0xBEEF, parsed.streamId)
            assertEquals(encoder.sourceSymbols, parsed.blockCount)
            assertEquals(esi, parsed.esi)
            assertEquals(blockSize, parsed.blockSize)

            val expected = ByteArray(blockSize)
            encoder.encode(esi, expected, 0)
            assertArrayEquals(
                expected,
                parsed.payload.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + blockSize)
            )
        }
    }

    @Test
    fun `header frames round trip through the codec`() {
        val blockSize = 256
        val buffer = ByteArray(Protocol.frameLength(blockSize))
        FrameCodec.writeHeaderFrame(
            out = buffer,
            streamId = 1234,
            blockCount = 99,
            payloadSize = 25_000,
            payloadCrc32 = -558_907_665,
            blockSize = blockSize,
            flags = Protocol.FLAG_DEFLATE,
            originalSize = 40_000,
            nameBytes = "holiday photo.jpg".toByteArray(Charsets.UTF_8)
        )

        val parsed = FrameCodec.parse(buffer.copyOf())
        assertTrue(parsed is Frame.Header)
        parsed as Frame.Header
        assertEquals(1234, parsed.streamId)
        assertEquals(99, parsed.blockCount)
        assertEquals(25_000, parsed.payloadSize)
        assertEquals(-558_907_665, parsed.payloadCrc32)
        assertEquals(blockSize, parsed.blockSize)
        assertEquals(40_000, parsed.originalSize)
        assertEquals("holiday photo.jpg", parsed.fileName)
        assertTrue(parsed.isDeflated)
    }

    @Test
    fun `corrupted frames are rejected`() {
        val blockSize = 256
        val encoder = RaptorQEncoder(Random(6).nextBytes(10_000), blockSize)
        val buffer = ByteArray(Protocol.frameLength(blockSize))
        FrameCodec.writeDataFrame(buffer, 7, encoder.sourceSymbols, 3, encoder)
        assertNotNull(FrameCodec.parse(buffer.copyOf()))

        val flipped = buffer.copyOf()
        flipped[50] = (flipped[50].toInt() xor 0x01).toByte()
        assertNull(FrameCodec.parse(flipped))
    }

    @Test
    fun `frames from the old LT protocol are ignored`() {
        val blockSize = 256
        val encoder = RaptorQEncoder(Random(7).nextBytes(2_000), blockSize)
        val buffer = ByteArray(Protocol.frameLength(blockSize))
        FrameCodec.writeDataFrame(buffer, 7, encoder.sourceSymbols, 0, encoder)
        // Rewrite as version 1 with a valid CRC: a sender running the previous release.
        buffer[1] = ((1 shl 4) or Protocol.TYPE_DATA).toByte()
        val crc = Crc16.compute(buffer, 0, buffer.size - 2)
        buffer[buffer.size - 2] = (crc ushr 8).toByte()
        buffer[buffer.size - 1] = crc.toByte()
        assertNull(FrameCodec.parse(buffer))
    }
}
