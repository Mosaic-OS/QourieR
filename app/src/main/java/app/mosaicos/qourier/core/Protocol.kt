package app.mosaicos.qourier.core

import app.mosaicos.qourier.core.raptorq.RaptorQEncoder

/**
 * Wire format carried inside each QR code.
 *
 * Every frame is a fixed-length byte array:
 *
 *   [0]              magic 0x51 ('Q')
 *   [1]              (version shl 4) or type
 *   [2 .. L-3]       body, zero padded
 *   [L-2 .. L-1]     CRC-16 over bytes [0 .. L-3]
 *
 * DATA body (type 1) -- self describing on purpose, so the receiver can start decoding
 * immediately without having caught a header first:
 *   [2..3]   streamId          u16
 *   [4..7]   blockCount (K)    i32   source symbols in the RaptorQ block
 *   [8..11]  ESI               i32   RaptorQ encoding symbol ID: < K source, >= K repair
 *   [12..]   encoding symbol, exactly blockSize bytes
 *
 * Version 2 is RaptorQ (RFC 6330); version 1 was an LT code. The version nibble keeps the two
 * from ever being mixed: each side ignores the other's frames.
 *
 * HEADER body (type 0) -- interleaved into the stream a few times per second:
 *   [2..3]   streamId          u16
 *   [4..7]   blockCount (K)    i32
 *   [8..11]  payloadSize       i32   (bytes on the wire, after optional deflate)
 *   [12..15] payloadCrc32      i32
 *   [16..17] blockSize         u16
 *   [18]     flags             u8    (bit0 = deflate)
 *   [19..22] originalSize      i32   (for the progress UI)
 *   [23]     nameLength        u8
 *   [24..]   file name, UTF-8
 */
object Protocol {

    const val MAGIC: Byte = 0x51
    const val VERSION = 2

    const val TYPE_HEADER = 0
    const val TYPE_DATA = 1

    const val FLAG_DEFLATE = 0x01

    /** magic + version/type + streamId + blockCount + ESI + crc16 */
    const val DATA_OVERHEAD = 1 + 1 + 2 + 4 + 4 + 2

    /** Fixed part of the header body, before the file name. */
    private const val HEADER_FIXED = 1 + 1 + 2 + 4 + 4 + 4 + 2 + 1 + 4 + 1 + 2

    fun frameLength(blockSize: Int): Int = blockSize + DATA_OVERHEAD

    fun maxNameBytes(blockSize: Int): Int = (frameLength(blockSize) - HEADER_FIXED).coerceAtLeast(0)
}

sealed class Frame {
    data class Header(
        val streamId: Int,
        val blockCount: Int,
        val payloadSize: Int,
        val payloadCrc32: Int,
        val blockSize: Int,
        val flags: Int,
        val originalSize: Int,
        val fileName: String
    ) : Frame() {
        val isDeflated: Boolean get() = flags and Protocol.FLAG_DEFLATE != 0
    }

    /**
     * [payload] is the full frame buffer; the block bytes live at [payloadOffset] and run for
     * [blockSize] bytes. Kept as a view rather than a copy so the hot decode path allocates once.
     */
    class Data(
        val streamId: Int,
        val blockCount: Int,
        val esi: Int,
        val payload: ByteArray,
        val payloadOffset: Int,
        val blockSize: Int
    ) : Frame()
}

object FrameCodec {

    // ---- writing -------------------------------------------------------------------------

    fun writeDataFrame(
        out: ByteArray,
        streamId: Int,
        blockCount: Int,
        esi: Int,
        encoder: RaptorQEncoder
    ) {
        java.util.Arrays.fill(out, 0.toByte())
        out[0] = Protocol.MAGIC
        out[1] = ((Protocol.VERSION shl 4) or Protocol.TYPE_DATA).toByte()
        putShort(out, 2, streamId)
        putInt(out, 4, blockCount)
        putInt(out, 8, esi)
        encoder.encode(esi, out, 12)
        seal(out)
    }

    fun writeHeaderFrame(
        out: ByteArray,
        streamId: Int,
        blockCount: Int,
        payloadSize: Int,
        payloadCrc32: Int,
        blockSize: Int,
        flags: Int,
        originalSize: Int,
        nameBytes: ByteArray
    ) {
        java.util.Arrays.fill(out, 0.toByte())
        out[0] = Protocol.MAGIC
        out[1] = ((Protocol.VERSION shl 4) or Protocol.TYPE_HEADER).toByte()
        putShort(out, 2, streamId)
        putInt(out, 4, blockCount)
        putInt(out, 8, payloadSize)
        putInt(out, 12, payloadCrc32)
        putShort(out, 16, blockSize)
        out[18] = flags.toByte()
        putInt(out, 19, originalSize)
        val n = minOf(nameBytes.size, 255, out.size - 24 - 2)
        out[23] = n.toByte()
        System.arraycopy(nameBytes, 0, out, 24, n)
        seal(out)
    }

    private fun seal(out: ByteArray) {
        val crc = Crc16.compute(out, 0, out.size - 2)
        putShort(out, out.size - 2, crc)
    }

    // ---- reading -------------------------------------------------------------------------

    fun parse(bytes: ByteArray): Frame? {
        if (bytes.size < Protocol.DATA_OVERHEAD + 1) return null
        if (bytes[0] != Protocol.MAGIC) return null

        val expected = Crc16.compute(bytes, 0, bytes.size - 2)
        if (expected != getShort(bytes, bytes.size - 2)) return null

        val verType = bytes[1].toInt() and 0xFF
        if ((verType ushr 4) != Protocol.VERSION) return null

        return when (verType and 0x0F) {
            Protocol.TYPE_DATA -> {
                val blockSize = bytes.size - Protocol.DATA_OVERHEAD
                if (blockSize <= 0) return null
                Frame.Data(
                    streamId = getShort(bytes, 2),
                    blockCount = getInt(bytes, 4),
                    esi = getInt(bytes, 8),
                    payload = bytes,
                    payloadOffset = 12,
                    blockSize = blockSize
                )
            }

            Protocol.TYPE_HEADER -> {
                if (bytes.size < 26) return null
                val nameLen = bytes[23].toInt() and 0xFF
                if (24 + nameLen > bytes.size - 2) return null
                val name = String(bytes, 24, nameLen, Charsets.UTF_8)
                Frame.Header(
                    streamId = getShort(bytes, 2),
                    blockCount = getInt(bytes, 4),
                    payloadSize = getInt(bytes, 8),
                    payloadCrc32 = getInt(bytes, 12),
                    blockSize = getShort(bytes, 16),
                    flags = bytes[18].toInt() and 0xFF,
                    originalSize = getInt(bytes, 19),
                    fileName = name
                )
            }

            else -> null
        }
    }

    // ---- big-endian helpers --------------------------------------------------------------

    private fun putShort(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte()
        b[off + 1] = v.toByte()
    }

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    private fun getShort(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun getInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}
