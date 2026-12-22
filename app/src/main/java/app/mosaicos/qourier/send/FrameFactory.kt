package app.mosaicos.qourier.send

import app.mosaicos.qourier.core.FrameCodec
import app.mosaicos.qourier.core.Preset
import app.mosaicos.qourier.core.Protocol
import app.mosaicos.qourier.core.raptorq.RaptorQEncoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Produces ready-to-draw QR codes on a pool of background threads, well ahead of the renderer.
 *
 * Codes are produced one at a time rather than a screenful at a time: the renderer takes one per
 * code on screen as each is replaced, so it consumes them individually. Because fountain frames
 * are order independent, generation parallelises for free -- each worker claims a slot from an
 * atomic counter and races ahead. The renderer never blocks on Reed-Solomon encoding.
 *
 * Module buffers cycle back through [recycle] once the renderer has copied them to the screen,
 * so a 120-codes-a-second stream does not allocate 120 buffers a second.
 */
class FrameFactory(
    private val payload: ByteArray,
    private val preset: Preset,
    private val streamId: Int,
    fileName: String,
    private val payloadCrc32: Int,
    private val originalSize: Int,
    private val flags: Int
) {

    /** Built here, so the one expensive encoding step (solving for the RaptorQ intermediate
     *  symbols) happens wherever the factory is constructed -- SendSession.prepare, off the
     *  main thread. Every symbol after that costs a handful of XORs. */
    private val encoder = RaptorQEncoder(payload, preset.blockSize)
    val blockCount: Int get() = encoder.sourceSymbols

    private val frameLength = preset.frameLength
    private val nameBytes: ByteArray = run {
        val raw = fileName.toByteArray(Charsets.UTF_8)
        val max = Protocol.maxNameBytes(preset.blockSize).coerceAtMost(255)
        if (raw.size <= max) raw else raw.copyOf(max)
    }

    /**
     * Roughly one header a second at the preset's full rate. Data frames are self-describing, so
     * the receiver decodes without a header; it only needs one to name and verify the result.
     */
    private val headerInterval = (preset.codesPerFrame * preset.maxCodeFps).coerceIn(16, 120)

    /** Global index of the next code to build. */
    private val codeSlot = AtomicInteger(0)

    /**
     * The next encoding symbol ID. A separate counter so the ESIs stay gap-free despite header
     * frames: 0 .. K-1 are the source symbols (a clean pass needs nothing else), every ESI after
     * that is a fresh repair symbol.
     */
    private val dataCounter = AtomicInteger(0)

    private val queue = ArrayBlockingQueue<QrMatrix>(QUEUE_DEPTH)
    private val spare = ArrayBlockingQueue<ByteArray>(QUEUE_DEPTH)
    private val workers = ArrayList<Thread>()

    @Volatile
    private var running = false

    val producedCodes = AtomicLong(0)

    /** Throws if the preset's frame does not fit its QR version -- surfaced before we start. */
    fun validate() {
        val probe = ByteArray(frameLength)
        FrameCodec.writeDataFrame(probe, streamId, encoder.sourceSymbols, 0, encoder)
        QrEncoder(preset.qrVersion, preset.ecc).encode(probe)
    }

    fun start() {
        if (running) return
        running = true
        val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)
        repeat(threads) { index ->
            val t = Thread({ produceLoop() }, "qr-encode-$index")
            t.priority = Thread.NORM_PRIORITY + 1
            t.isDaemon = true
            workers.add(t)
            t.start()
        }
    }

    fun stop() {
        running = false
        for (t in workers) t.interrupt()
        workers.clear()
        queue.clear()
        spare.clear()
    }

    /** Non-blocking: the renderer keeps the current code up if we are momentarily dry. */
    fun poll(): QrMatrix? = queue.poll()

    /** Hands a code's buffer back once its pixels are on the screen. */
    fun recycle(code: QrMatrix) {
        spare.offer(code.modules)
    }

    fun queueDepth(): Int = queue.size

    private fun produceLoop() {
        val qr = QrEncoder(preset.qrVersion, preset.ecc)
        val scratch = ByteArray(frameLength)
        while (running) {
            try {
                val code = buildCode(qr, scratch, codeSlot.getAndIncrement())
                var offered = false
                while (running && !offered) {
                    offered = queue.offer(code, 50, TimeUnit.MILLISECONDS)
                }
                if (offered) producedCodes.incrementAndGet()
            } catch (_: InterruptedException) {
                return
            } catch (_: Throwable) {
                // A single bad frame must never take the stream down; drop it and continue.
            }
        }
    }

    private fun buildCode(qr: QrEncoder, scratch: ByteArray, slot: Int): QrMatrix {
        // A short burst of headers up front so the receiver names the file immediately, then a
        // steady trickle so a late-joining receiver never waits long.
        val isHeader = slot < INITIAL_HEADERS || slot % headerInterval == 0
        if (isHeader) {
            FrameCodec.writeHeaderFrame(
                out = scratch,
                streamId = streamId,
                blockCount = encoder.sourceSymbols,
                payloadSize = payload.size,
                payloadCrc32 = payloadCrc32,
                blockSize = preset.blockSize,
                flags = flags,
                originalSize = originalSize,
                nameBytes = nameBytes
            )
        } else {
            val esi = dataCounter.getAndIncrement()
            FrameCodec.writeDataFrame(scratch, streamId, encoder.sourceSymbols, esi, encoder)
        }
        return qr.encode(scratch, spare.poll())
    }

    private companion object {
        const val QUEUE_DEPTH = 24
        const val INITIAL_HEADERS = 3
    }
}
