package app.mosaicos.qourier.recv

import app.mosaicos.qourier.core.FrameCodec
import app.mosaicos.qourier.core.Protocol
import app.mosaicos.qourier.core.raptorq.RaptorQEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.random.Random

/**
 * The receive path end to end, minus the camera: frames as the sender writes them, delivered
 * with the loss, repetition and reordering a camera produces.
 */
class ReceiveSessionTest {

    /** Runs the RaptorQ solve inline, so the tests are deterministic. */
    private val inline = Executor { it.run() }

    private class Stream(
        val payload: ByteArray,
        val blockSize: Int,
        val flags: Int = 0,
        val originalSize: Int = payload.size,
        val streamId: Int = 0x1234
    ) {
        val encoder = RaptorQEncoder(payload, blockSize)
        val k: Int get() = encoder.sourceSymbols
        private val crc = CRC32().apply { update(payload) }.value.toInt()

        fun data(esi: Int): ByteArray = ByteArray(Protocol.frameLength(blockSize)).also {
            FrameCodec.writeDataFrame(it, streamId, encoder.sourceSymbols, esi, encoder)
        }

        fun header(): ByteArray = ByteArray(Protocol.frameLength(blockSize)).also {
            FrameCodec.writeHeaderFrame(
                out = it,
                streamId = streamId,
                blockCount = encoder.sourceSymbols,
                payloadSize = payload.size,
                payloadCrc32 = crc,
                blockSize = blockSize,
                flags = flags,
                originalSize = originalSize,
                nameBytes = "photo.jpg".toByteArray()
            )
        }
    }

    @Test
    fun `completes through loss and repeated captures with about K symbols`() {
        val original = Random(1).nextBytes(60_000)
        val stream = Stream(original, blockSize = 1451)
        val session = ReceiveSession(inline)
        val rnd = Random(2)

        session.submit(listOf(stream.header()))
        var esi = 0
        var repeatsSent = 0
        while (session.state.value.done == null && esi < stream.k * 10) {
            val frame = stream.data(esi++)
            if (rnd.nextDouble() < 0.4) continue // the camera missed it
            // The same code is usually captured more than once.
            val copies = 1 + rnd.nextInt(3)
            repeatsSent += copies - 1
            repeat(copies) { session.submit(listOf(frame)) }
        }

        val state = session.state.value
        val done = state.done
        assertNotNull(done)
        assertArrayEquals(original, done!!.bytes)
        assertEquals("photo.jpg", done.fileName)
        assertEquals(1f, state.progress)
        assertNull(state.error)
        // The point of RaptorQ: K distinct symbols, give or take two -- not 1.3 K.
        assertTrue("needed ${state.codesNew} for K=${stream.k}", state.codesNew <= stream.k + 2)
        assertTrue(state.codesRepeated in 1..repeatsSent.toLong())
    }

    @Test
    fun `the header arriving last completes the transfer`() {
        val original = Random(3).nextBytes(20_000)
        val stream = Stream(original, blockSize = 652)
        val session = ReceiveSession(inline)

        // Repair symbols only, then the header.
        for (esi in stream.k until stream.k * 2 + 2) session.submit(listOf(stream.data(esi)))
        assertNull("no header yet, so nothing to verify against", session.state.value.done)

        session.submit(listOf(stream.header()))
        val done = session.state.value.done
        assertNotNull(done)
        assertArrayEquals(original, done!!.bytes)
    }

    @Test
    fun `deflated payloads are inflated after verification`() {
        val original = ByteArray(50_000) { (it % 17).toByte() } // compresses well
        val stream = deflatedStream(deflate(original), originalSize = original.size)
        val session = ReceiveSession(inline)

        session.submit(listOf(stream.header()))
        var esi = 0
        while (session.state.value.done == null && esi < 10_000) {
            session.submit(listOf(stream.data(esi)))
            esi += 2 // every other code: half the source symbols, then repairs fill in
        }
        assertArrayEquals(original, session.state.value.done!!.bytes)
    }

    @Test
    fun `an incomplete deflate stream is an error, not a shorter file`() {
        val original = Random(10).nextBytes(20_000)
        val deflated = deflate(original)
        // The checksum covers the compressed bytes, so it matches in every one of these.
        for (cut in listOf(1, 4, 5, 1_000, 15_000)) {
            val state = receive(deflatedStream(deflated.copyOf(deflated.size - cut), original.size))
            assertNull("$cut bytes missing", state.done)
            assertEquals("$cut bytes missing", ReceiveSession.Error.DECOMPRESSION_FAILED, state.error)
        }
    }

    @Test
    fun `a deflate stream must match the size in the header`() {
        val original = ByteArray(50_000) { (it % 17).toByte() }
        val deflated = deflate(original)
        val wrong = listOf(Int.MIN_VALUE, -1, 0, 1, original.size - 1, original.size + 1, Int.MAX_VALUE)
        for (size in wrong) {
            val state = receive(deflatedStream(deflated, size))
            assertNull("claims $size", state.done)
            assertEquals("claims $size", ReceiveSession.Error.DECOMPRESSION_FAILED, state.error)
        }
    }

    @Test
    fun `a stream that failed to decompress starts over and can still complete`() {
        val original = ByteArray(50_000) { (it % 17).toByte() }
        val deflated = deflate(original)
        val session = ReceiveSession(inline)
        assertNotNull(receive(deflatedStream(deflated, original.size + 1), session).error)

        val state = receive(deflatedStream(deflated, original.size), session)
        assertArrayEquals(original, state.done?.bytes)
        assertNull("the earlier error is history", state.error)
    }

    @Test
    fun `anything behind the deflate stream is an error`() {
        val original = ByteArray(50_000) { (it % 17).toByte() }
        val deflated = deflate(original)
        // The first stream is complete and the right size, and the checksum covers all of it.
        for (extra in listOf(ByteArray(1), Random(11).nextBytes(300), deflated)) {
            val state = receive(deflatedStream(deflated + extra, original.size))
            assertNull("${extra.size} bytes extra", state.done)
            assertEquals(ReceiveSession.Error.DECOMPRESSION_FAILED, state.error)
        }
    }

    @Test
    fun `after an error the next attempt shows its progress, and the error until it works out`() {
        val original = ByteArray(50_000) { (it % 17).toByte() }
        val deflated = deflate(original)
        val session = ReceiveSession(inline)
        val failed = receive(deflatedStream(deflated, original.size + 1), session)
        assertEquals(ReceiveSession.Error.DECOMPRESSION_FAILED, failed.error)
        assertFalse("nothing under way yet", failed.hasStream)

        val again = deflatedStream(deflated, original.size)
        session.submit(listOf(again.data(0)))
        val state = session.state.value
        assertTrue("collecting again", state.hasStream)
        assertEquals(1L, state.codesNew)
        assertEquals(ReceiveSession.Error.DECOMPRESSION_FAILED, state.error)

        assertNull(receive(again, session).error)
    }

    @Test
    fun `an error is forgotten when another file starts`() {
        val session = ReceiveSession(inline)
        val original = ByteArray(5_000) { (it % 17).toByte() }
        assertNotNull(receive(deflatedStream(deflate(original), 1), session).error)

        session.submit(listOf(Stream(Random(12).nextBytes(5_000), blockSize = 256, streamId = 0x4321).data(0)))
        assertNull(session.state.value.error)
        assertTrue(session.state.value.hasStream)
    }

    @Test
    fun `a solve that breaks is an error, and the file can still be received`() {
        val original = Random(13).nextBytes(20_000)
        val stream = Stream(original, blockSize = 256)
        var broken = true
        val session = ReceiveSession(inline) { decoder, symbols ->
            if (broken) throw OutOfMemoryError() else decoder.decode(symbols)
        }
        for (esi in 0 until stream.k) session.submit(listOf(stream.data(esi)))
        assertEquals(ReceiveSession.Error.SOLVE_FAILED, session.state.value.error)
        assertFalse(session.state.value.hasStream)

        broken = false
        assertArrayEquals(original, receive(stream, session).done?.bytes)
    }

    @Test
    fun `a solve that never works out ends in an error, not at 99 percent`() {
        val stream = Stream(Random(14).nextBytes(5_000), blockSize = 256)
        var attempts = 0
        val session = ReceiveSession(inline) { _, _ -> attempts++; null }
        var esi = 0
        while (session.state.value.error == null && esi < stream.k + 1_000) session.submit(listOf(stream.data(esi++)))
        assertEquals(ReceiveSession.Error.SOLVE_FAILED, session.state.value.error)
        assertTrue("it did try with more symbols first", attempts > 10)
    }

    private fun deflate(input: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        out.toByteArray()
    }

    private fun deflatedStream(deflated: ByteArray, originalSize: Int) =
        Stream(deflated, blockSize = 256, flags = Protocol.FLAG_DEFLATE, originalSize = originalSize)

    /** Every symbol once, in order, then the header, which is what completes the transfer. */
    private fun receive(stream: Stream, session: ReceiveSession = ReceiveSession(inline)): ReceiveSession.State {
        for (esi in 0 until stream.k) session.submit(listOf(stream.data(esi)))
        session.submit(listOf(stream.header()))
        return session.state.value
    }

    @Test
    fun `a new stream id starts over`() {
        val first = Stream(Random(4).nextBytes(5_000), blockSize = 256)
        val session = ReceiveSession(inline)
        session.submit(listOf(first.data(0), first.data(1)))
        assertEquals(first.streamId, session.state.value.streamId)

        // A different sender stream: a new stream is published immediately, throttle or not.
        val second = Stream(Random(5).nextBytes(9_000), blockSize = 512, streamId = 0x4321)
        session.submit(listOf(second.data(0)))

        assertEquals(0x4321, session.state.value.streamId)
        assertEquals(second.k, session.state.value.blockCount)
        assertEquals(1L, session.state.value.codesNew)
    }

    @Test
    fun `a solve that finishes after the stream changed is discarded`() {
        val queued = ArrayList<Runnable>()
        val session = ReceiveSession(Executor { queued.add(it) })
        val first = Stream(Random(6).nextBytes(4_000), blockSize = 256)
        session.submit(listOf(first.header()))
        for (esi in 0 until first.k + 2) session.submit(listOf(first.data(esi + 1))) // no ESI 0: a real solve
        assertEquals(1, queued.size)
        assertTrue(session.state.value.solving)

        // The sender restarts with another file before the solve completes.
        val second = Stream(Random(7).nextBytes(4_000), blockSize = 256, streamId = 0x7777)
        session.submit(listOf(second.data(0)))
        queued.single().run()

        val state = session.state.value
        assertNull(state.done)
        assertNull(state.error)
        assertEquals(0x7777, state.streamId)
    }

    @Test
    fun `the result reports the catch rate from the ESI span`() {
        val stream = Stream(Random(9).nextBytes(40_000), blockSize = 400)
        val session = ReceiveSession(inline)
        session.submit(listOf(stream.header()))
        var esi = 0
        while (session.state.value.done == null && esi < 10_000) {
            if (esi % 2 == 0) session.submit(listOf(stream.data(esi))) // every other code caught
            esi++
        }
        val done = session.state.value.done
        assertNotNull(done)
        assertEquals(0.50, done!!.catchRate, 0.01)
    }

    @Test
    fun `solving runs on the session's own thread`() {
        val original = Random(8).nextBytes(30_000)
        val stream = Stream(original, blockSize = 300)
        val session = ReceiveSession() // real background solver
        try {
            session.submit(listOf(stream.header()))
            for (esi in stream.k / 2 until stream.k * 2) session.submit(listOf(stream.data(esi)))
            val deadline = System.nanoTime() + 5_000_000_000L
            while (session.state.value.done == null && System.nanoTime() < deadline) Thread.sleep(10)
            assertArrayEquals(original, session.state.value.done?.bytes)
        } finally {
            session.close()
        }
    }
}
