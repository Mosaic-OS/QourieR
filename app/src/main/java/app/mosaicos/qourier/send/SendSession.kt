package app.mosaicos.qourier.send

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.mosaicos.qourier.R
import app.mosaicos.qourier.core.Preset
import app.mosaicos.qourier.core.Protocol
import app.mosaicos.qourier.core.raptorq.RaptorQDecoder
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.random.Random

data class PickedFile(
    val uri: Uri,
    val name: String,
    /** Null if the app the file belongs to does not say, as some cloud drives do. */
    val size: Long?
)

/** Why a file cannot be sent; the screen turns it into text. */
enum class SendError { FILE_TOO_LARGE, CANNOT_OPEN, EMPTY, TOO_LARGE_FOR_PRESET, CANNOT_PREPARE }

class SendException(val error: SendError) : Exception(error.name)

/** Everything the sender needs after the file has been read and prepared. */
class SendSession private constructor(
    val file: PickedFile,
    val preset: Preset,
    val payloadSize: Int,
    val originalSize: Int,
    val compressed: Boolean,
    val factory: FrameFactory
) {
    val blockCount: Int get() = factory.blockCount

    /** Seconds for one full pass of the systematic blocks at [codesPerSecond] on screen. */
    fun secondsPerPass(codesPerSecond: Float): Double =
        if (codesPerSecond <= 0f) Double.NaN else blockCount / codesPerSecond.toDouble()

    fun start() = factory.start()
    fun stop() = factory.stop()

    companion object {

        /** Held entirely in memory; QR is not the transport for anything larger than this. */
        const val MAX_FILE_MEGABYTES = 32
        private const val MAX_FILE_BYTES = MAX_FILE_MEGABYTES * 1024L * 1024

        fun readMetadata(context: Context, uri: Uri): PickedFile {
            var name = context.getString(R.string.send_default_file_name)
            var size: Long? = null
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
            // Not reported: leave it at that. Opening the file to find out could download all of it.
            return PickedFile(uri, name.substringAfterLast('/'), size?.takeIf { it >= 0 })
        }

        /** Blocking; call from a background dispatcher. */
        fun prepare(context: Context, file: PickedFile, preset: Preset): SendSession {
            val expected = file.size ?: 0L
            if (expected > MAX_FILE_BYTES) throw SendException(SendError.FILE_TOO_LARGE)

            // The reported size is only a hint: it can be missing or wrong, so the read below
            // enforces the limit as well.
            var raw: ByteArray? = context.contentResolver.openInputStream(file.uri)?.use { input ->
                val out = ByteArrayOutputStream(expected.coerceIn(8 * 1024L, MAX_FILE_BYTES).toInt())
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FILE_BYTES) throw SendException(SendError.FILE_TOO_LARGE)
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (raw == null) throw SendException(SendError.CANNOT_OPEN)
            val originalSize = raw.size
            if (originalSize == 0) throw SendException(SendError.EMPTY)

            // Deflate only if it actually pays: already-compressed formats (jpg, mp4, zip)
            // would otherwise grow slightly and cost CPU for nothing.
            val deflated = deflate(raw)
            val useDeflate = deflated != null
            val payload = if (deflated != null) {
                raw = null // joining the pieces takes room for the file once more
                join(deflated)
            } else {
                raw
            }

            // One RaptorQ source block holds at most 56,403 symbols. Unreachable at the 32 MB cap
            // with today's presets, but a smaller preset or a bigger cap would hit it.
            val symbols = (payload.size + preset.blockSize - 1) / preset.blockSize
            if (symbols > RaptorQDecoder.MAX_SOURCE_SYMBOLS) {
                throw SendException(SendError.TOO_LARGE_FOR_PRESET)
            }

            val crc = CRC32().apply { update(payload) }.value.toInt()
            val streamId = Random.nextInt(1, 0xFFFF)

            val factory = FrameFactory(
                payload = payload,
                preset = preset,
                streamId = streamId,
                fileName = file.name,
                payloadCrc32 = crc,
                originalSize = originalSize,
                flags = if (useDeflate) Protocol.FLAG_DEFLATE else 0
            )
            factory.validate()

            return SendSession(
                file = file,
                preset = preset,
                payloadSize = payload.size,
                originalSize = originalSize,
                compressed = useDeflate,
                factory = factory
            )
        }

        /** At least 3 % smaller. In Long: from 21 MB up, size * 97 no longer fits an Int. */
        internal fun deflatePays(rawSize: Int, deflatedSize: Int): Boolean =
            deflatedSize * 100L <= rawSize * 97L

        /**
         * [input] compressed, or null if that does not pay (or fails): it gives up as soon as the
         * output is too long. In pieces, so nothing has to be copied over as the output grows.
         */
        internal fun deflate(input: ByteArray): List<ByteArray>? {
            val deflater = Deflater(Deflater.BEST_COMPRESSION)
            return try {
                deflater.setInput(input)
                deflater.finish()
                val pieces = ArrayList<ByteArray>()
                var size = 0
                while (!deflater.finished()) {
                    val piece = ByteArray(PIECE_BYTES)
                    var used = 0
                    while (used < piece.size && !deflater.finished()) {
                        val n = deflater.deflate(piece, used, piece.size - used)
                        if (n <= 0 && !deflater.finished()) return null
                        used += n
                    }
                    size += used
                    if (!deflatePays(input.size, size)) return null
                    pieces.add(if (used == piece.size) piece else piece.copyOf(used))
                }
                pieces
            } catch (_: Throwable) {
                null
            } finally {
                deflater.end()
            }
        }

        internal fun join(pieces: List<ByteArray>): ByteArray {
            val out = ByteArray(pieces.sumOf { it.size })
            var at = 0
            for (piece in pieces) {
                piece.copyInto(out, at)
                at += piece.size
            }
            return out
        }

        private const val PIECE_BYTES = 64 * 1024
    }
}
