package app.mosaicos.qourier.recv

import app.mosaicos.qourier.core.Frame
import app.mosaicos.qourier.core.FrameCodec
import app.mosaicos.qourier.core.raptorq.RaptorQDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * Collects QR frames until RaptorQ can rebuild the file.
 *
 * Frames arrive from several decoder threads at once; all mutation happens under the instance
 * lock, which is cheap next to the QR decode that produced the frame. Collecting is just storing
 * symbols. Once K distinct symbols are in, the RaptorQ solve runs on [solver], off the camera's
 * threads; the ~1 % of the time K symbols are not quite enough, it runs again two symbols later.
 *
 * When something goes wrong the stream is dropped and, as long as the sender keeps going, simply
 * collected again. The error stays in [State] next to the new progress until that works out.
 *
 * The UI observes [state], republished at most every [PUBLISH_INTERVAL_NANOS] -- at a hundred
 * codes a second, publishing every one would just recompose the screen for nothing -- except for
 * events the user must see at once: a new stream, the file name, solving, completion, an error.
 */
class ReceiveSession(
    private val solver: Executor = newSolverThread(),
    /** Null while the symbols do not determine the file yet. Replaceable for the tests. */
    private val decode: (RaptorQDecoder, Map<Int, ByteArray>) -> ByteArray? = RaptorQDecoder::decode
) {

    /** What the camera pipeline is doing, as reported by [QrAnalyzer]. */
    data class CaptureStats(
        val width: Int = 0,
        val height: Int = 0,
        val cameraFps: Float = 0f,
        val decodesPerSecond: Float = 0f,
        val decodeMillis: Float = 0f,
        val codesPerCapture: Float = 0f,
        val workers: Int = 0,
        /** Share of camera frames skipped because every decoder thread was busy. */
        val skipped: Float = 0f
    )

    data class State(
        val streamId: Int = -1,
        /** K: source symbols in the stream, and (to within a symbol or two) how many it takes. */
        val blockCount: Int = 0,
        val fileName: String? = null,
        val originalSize: Int = 0,
        val compressed: Boolean = false,
        /** Distinct symbols collected (by ESI). */
        val codesNew: Long = 0,
        /** Codes received again -- the same code caught by more than one camera frame. */
        val codesRepeated: Long = 0,
        /** New codes x symbol size per second: the rate at which the file is coming in. */
        val bytesPerSecond: Double = 0.0,
        /** True while the RaptorQ solve runs. */
        val solving: Boolean = false,
        val capture: CaptureStats = CaptureStats(),
        val done: Done? = null,
        /** Why the last attempt failed. With [hasStream], the next one is already under way. */
        val error: Error? = null
    ) {
        /** RaptorQ needs K distinct symbols, give or take one, so symbols / K is an honest bar.
         *  Only a verified file reaches 100 %. */
        val progress: Float
            get() = when {
                done != null -> 1f
                blockCount <= 0 -> 0f
                else -> (codesNew.toFloat() / blockCount).coerceAtMost(0.99f)
            }

        val hasStream: Boolean get() = blockCount > 0
    }

    /** What went wrong; the screen turns it into text. */
    enum class Error { SOLVE_FAILED, MALFORMED_HEADER, CHECKSUM_MISMATCH, DECOMPRESSION_FAILED }

    /**
     * A received file. [fileName] is safe to use, and empty if the sender's name had nothing
     * usable in it. [catchRate] is the share of the codes shown meanwhile that were caught: the
     * sender numbers codes consecutively, so it is the distinct codes over the ESI span.
     */
    class Done(val fileName: String, val bytes: ByteArray, val seconds: Double, val catchRate: Double)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var decoder: RaptorQDecoder? = null
    private var header: Frame.Header? = null
    private var streamId = -1
    private var blockCount = 0
    private var blockSize = 0
    private var startedAtNanos = 0L
    private var codesNew = 0L
    private var codesRepeated = 0L

    /** The K source symbols once solved; waiting only for a header if none has arrived yet. */
    private var solved: ByteArray? = null
    private var solving = false
    private var nextAttemptAt = 0

    /** Bumped whenever the stream is dropped, so a solve that finishes late for it is ignored. */
    private var generation = 0

    private var capture = CaptureStats()
    private var done: Done? = null
    private var error: Error? = null

    /** The stream [error] is about. */
    private var failedStreamId = -1

    private var lastPublishNanos = 0L
    private var urgent = false

    // The ESIs seen, for the catch rate.
    private var minEsi = Int.MAX_VALUE
    private var maxEsi = -1

    @Synchronized
    fun submit(codes: List<ByteArray>) {
        if (done != null) return
        for (code in codes) accept(code)
        publish()
    }

    @Synchronized
    fun reportCapture(stats: CaptureStats) {
        capture = stats
        publish()
    }

    @Synchronized
    fun reset() {
        dropStream()
        done = null
        error = null
        urgent = true
        publish()
    }

    /** Releases the solver thread, if this session owns one. */
    fun close() {
        (solver as? ExecutorService)?.shutdownNow()
    }

    /** Drops the stream because of [reason]. The next frame starts it over. */
    private fun fail(reason: Error) {
        error = reason
        failedStreamId = streamId
        urgent = true
        dropStream()
    }

    private fun dropStream() {
        decoder = null
        header = null
        streamId = -1
        blockCount = 0
        blockSize = 0
        startedAtNanos = 0L
        codesNew = 0
        codesRepeated = 0
        solved = null
        solving = false
        nextAttemptAt = 0
        generation++
        minEsi = Int.MAX_VALUE
        maxEsi = -1
    }

    private fun accept(code: ByteArray) {
        when (val frame = FrameCodec.parse(code) ?: return) {
            is Frame.Header -> {
                if (!adoptStream(frame.streamId, frame.blockCount, frame.blockSize)) return
                if (header != null) return
                header = frame
                urgent = true
                // The whole file can be solved before the first header is captured, in which
                // case the header is the thing that completes the transfer.
                if (solved != null) finish()
            }

            is Frame.Data -> {
                if (!adoptStream(frame.streamId, frame.blockCount, frame.blockSize)) return
                val active = decoder ?: return
                if (solved != null) return

                if (startedAtNanos == 0L) startedAtNanos = System.nanoTime()
                if (frame.esi < minEsi) minEsi = frame.esi
                if (frame.esi > maxEsi) maxEsi = frame.esi

                // At camera rates above the sender's code rate, and with several decoder
                // threads, most codes are read more than once.
                if (active.contains(frame.esi)) {
                    codesRepeated++
                    return
                }
                // K plus a margin is all RaptorQ ever needs; beyond that, stop storing.
                if (active.receivedCount >= blockCount + MAX_SPARE_SYMBOLS) return
                if (!active.add(frame.esi, frame.payload, frame.payloadOffset)) return
                codesNew++
                startSolveIfReady()
            }
        }
    }

    private fun startSolveIfReady() {
        val active = decoder ?: return
        if (solving || solved != null) return
        if (active.receivedCount < maxOf(blockCount, nextAttemptAt)) return

        solving = true
        urgent = true
        val snapshot = active.snapshot()
        val ticket = generation
        try {
            solver.execute {
                val result = runCatching { decode(active, snapshot) }
                solveFinished(ticket, result, snapshot.size)
            }
        } catch (_: RejectedExecutionException) {
            solving = false // closed
        }
    }

    @Synchronized
    private fun solveFinished(ticket: Int, result: Result<ByteArray?>, symbolsUsed: Int) {
        if (ticket != generation) return
        solving = false
        urgent = true
        val blocks = result.getOrNull()
        if (blocks != null) {
            solved = blocks
            finish()
        } else if (result.isFailure || symbolsUsed + 2 > blockCount + MAX_SPARE_SYMBOLS) {
            // The solve broke (out of memory, say), or no more symbols are kept to try it with.
            // Waiting for more would leave the bar at 99 % for good.
            fail(Error.SOLVE_FAILED)
        } else {
            // Not quite enough yet (about 1 in 100 times with exactly K); two more always are.
            nextAttemptAt = symbolsUsed + 2
            startSolveIfReady()
        }
        publish()
    }

    /** Returns false if the frame belongs to a stream we cannot use. */
    private fun adoptStream(id: Int, count: Int, frameBlockSize: Int): Boolean {
        if (count <= 0 || frameBlockSize <= 0) return false
        if (count > RaptorQDecoder.MAX_SOURCE_SYMBOLS) return false
        if (count.toLong() * frameBlockSize > MAX_PAYLOAD_BYTES) return false

        if (streamId == -1) {
            if (id != failedStreamId) error = null // that was about another file
            streamId = id
            blockCount = count
            blockSize = frameBlockSize
            decoder = RaptorQDecoder(count, frameBlockSize)
            startedAtNanos = 0L
            urgent = true
            return true
        }

        if (id != streamId) {
            // The sender restarted (new file, or a different preset). Start over rather than
            // mixing two files' symbols together.
            dropStream()
            return adoptStream(id, count, frameBlockSize)
        }

        return frameBlockSize == blockSize && count == blockCount
    }

    private fun publish() {
        val now = System.nanoTime()
        if (!urgent && now - lastPublishNanos < PUBLISH_INTERVAL_NANOS) return
        urgent = false
        lastPublishNanos = now

        val elapsed = if (startedAtNanos == 0L) 0.0 else (now - startedAtNanos) / 1e9
        val rate = if (elapsed > 0.25) codesNew * blockSize / elapsed else 0.0

        _state.value = State(
            streamId = streamId,
            blockCount = blockCount,
            fileName = header?.fileName,
            originalSize = header?.originalSize ?: 0,
            compressed = header?.isDeflated ?: false,
            codesNew = codesNew,
            codesRepeated = codesRepeated,
            bytesPerSecond = rate,
            solving = solving,
            capture = capture,
            done = done,
            error = error
        )
    }

    private fun finish() {
        try {
            verify()
        } catch (_: Throwable) {
            fail(Error.SOLVE_FAILED) // out of memory: it holds the file twice for a moment
        }
    }

    private fun verify() {
        val blocks = solved ?: return
        // Solved, but the header is what names and verifies the file. Without one yet, just
        // wait -- the sender emits headers about once a second.
        val meta = header ?: return
        urgent = true

        // A header that survived CRC-16 can still be nonsense if two frames were confused;
        // never trust its length further than the data we actually hold.
        if (meta.payloadSize <= 0 || meta.payloadSize > blocks.size) {
            fail(Error.MALFORMED_HEADER)
            return
        }

        val payload = if (meta.payloadSize == blocks.size) blocks else blocks.copyOf(meta.payloadSize)

        val actualCrc = CRC32().apply { update(payload) }.value.toInt()
        if (actualCrc != meta.payloadCrc32) {
            fail(Error.CHECKSUM_MISMATCH)
            return
        }

        val bytes = if (meta.isDeflated) {
            inflate(payload, meta.originalSize) ?: run {
                // The size it is checked against comes from the header, so start over here too.
                fail(Error.DECOMPRESSION_FAILED)
                return
            }
        } else {
            payload
        }

        val seconds = if (startedAtNanos == 0L) 0.0 else (System.nanoTime() - startedAtNanos) / 1e9
        done = Done(sanitize(meta.fileName), bytes, seconds, catchRate())
        error = null // an earlier attempt's, if there was one
        // The symbols are dead weight now; the file itself lives on in [done].
        decoder = null
        solved = null
    }

    /** Distinct codes caught, over the codes shown between the first and last one seen. */
    private fun catchRate(): Double {
        val shown = if (maxEsi < minEsi) 0L else maxEsi.toLong() - minEsi + 1
        return if (shown <= 0L) 0.0 else (codesNew.toDouble() / shown).coerceAtMost(1.0)
    }

    /**
     * Null unless [input] is one complete stream of exactly [expectedSize] bytes, and nothing else.
     * The CRC-32 only covers the compressed bytes, so a stream that stops short, runs on, or has
     * something behind it has to be caught here.
     * The output never grows past [expectedSize], which is itself capped.
     */
    private fun inflate(input: ByteArray, expectedSize: Int): ByteArray? {
        if (expectedSize <= 0 || expectedSize > MAX_PAYLOAD_BYTES) return null
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val out = ByteArray(expectedSize)
            var size = 0
            while (size < expectedSize) {
                val n = inflater.inflate(out, size, expectedSize - size)
                if (n == 0) break // finished early, or out of input
                size += n
            }
            // The end of the stream may only be read by one more call, which must yield nothing.
            val exact = size == expectedSize && inflater.inflate(ByteArray(1)) == 0
            if (exact && inflater.finished() && inflater.remaining == 0) out else null
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    /** Strips anything that would be illegal in a file name on the destination volume. */
    private fun sanitize(name: String): String {
        val builder = StringBuilder(name.length)
        for (ch in name) {
            builder.append(if (ch.code < 32 || ILLEGAL.indexOf(ch) >= 0) '_' else ch)
        }
        return builder.toString().trim().trim('.')
    }

    private companion object {
        val ILLEGAL = charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')
        const val MAX_PAYLOAD_BYTES = 64L * 1024 * 1024
        const val PUBLISH_INTERVAL_NANOS = 125_000_000L

        /** Symbols kept beyond K. RaptorQ needs K + 2 at most in practice; the rest is slack
         *  for symbols that arrive while a solve is running. */
        const val MAX_SPARE_SYMBOLS = 256

        fun newSolverThread(): ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "raptorq-solve").apply { isDaemon = true }
        }
    }
}
