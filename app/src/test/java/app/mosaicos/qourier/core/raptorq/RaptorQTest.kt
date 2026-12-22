package app.mosaicos.qourier.core.raptorq

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RaptorQTest {

    @Test
    fun `tables survived generation intact`() {
        assertEquals(251291136, RaptorQTables.V0[0])
        assertEquals(477 * RaptorQTables.SYSTEMATIC_COLUMNS, RaptorQTables.SYSTEMATIC.size)
        val last = RaptorQTables.SYSTEMATIC.size - RaptorQTables.SYSTEMATIC_COLUMNS
        assertEquals(RaptorQParams.MAX_SOURCE_SYMBOLS, RaptorQTables.SYSTEMATIC[last])
        // First rows of Table 2: K'=10 -> J=254, S=7, H=10, W=17.
        assertArrayEquals(intArrayOf(10, 254, 7, 10, 17), RaptorQTables.SYSTEMATIC.copyOf(5))
    }

    @Test
    fun `octet arithmetic matches RFC 6330 section 5_7`() {
        // OCT_LOG begins 0, 1, 25, 2, 50, 26, 198 (section 5.7.4).
        assertArrayEquals(intArrayOf(0, 1, 25, 2, 50, 26, 198), (1..7).map { Octets.LOG[it] }.toIntArray())
        for (a in 1 until 256) {
            assertEquals(1, Octets.mul(a, Octets.inv(a)))
            for (b in 0 until 256) assertEquals(Octets.mul(a, b), Octets.MUL[(a shl 8) or b].toInt() and 0xFF)
        }
        // The word-parallel multiply agrees with the table, octet by octet.
        val rnd = Random(1)
        repeat(2000) {
            val x = rnd.nextLong()
            val f = rnd.nextInt(256)
            val product = Symbols.mulWord(x, f)
            for (byte in 0 until 8) {
                val octet = ((x ushr (8 * byte)) and 0xFF).toInt()
                assertEquals(Octets.mul(octet, f).toLong(), (product ushr (8 * byte)) and 0xFF)
            }
        }
    }

    @Test
    fun `pack and unpack round trip any length`() {
        val rnd = Random(2)
        for (len in listOf(1, 7, 8, 9, 63, 64, 652, 1451, 2939)) {
            val bytes = rnd.nextBytes(len)
            val packed = LongArray(Symbols.words(len))
            Symbols.xorPacked(bytes, 0, len, packed)
            val back = ByteArray(len)
            Symbols.unpack(packed, back, 0, len)
            assertArrayEquals(bytes, back)
        }
    }

    @Test
    fun `the encoder is systematic`() {
        // Enc[] over the intermediate symbols must reproduce every source and padding symbol:
        // this only holds if every constraint row and the solver are right.
        val rnd = Random(3)
        for (k in listOf(1, 9, 10, 11, 37, 101, 500, 1280)) {
            val t = 48
            val data = rnd.nextBytes(k * t - rnd.nextInt(t)) // last symbol partly padded
            val encoder = RaptorQEncoder(data, t)
            assertEquals(k, encoder.sourceSymbols)
            val params = RaptorQParams.forSourceSymbols(k)
            val scratch = RaptorQEncoder.Scratch(Symbols.words(t))
            val expected = ByteArray(t)
            val actual = ByteArray(t)
            for (isi in 0 until params.kPrime) {
                encoder.symbolForIsi(isi.toLong(), scratch)
                Symbols.unpack(scratch.symbol, actual, 0, t)
                java.util.Arrays.fill(expected, 0)
                if (isi < k) encoder.encode(isi, expected, 0) // padding stays zero
                assertArrayEquals("K=$k ISI=$isi", expected, actual)
            }
        }
    }

    private fun trial(k: Int, t: Int, extra: Int, seed: Int, sourceShare: Double = 0.5): Boolean {
        val rnd = Random(seed)
        val data = rnd.nextBytes(k * t)
        val encoder = RaptorQEncoder(data, t)
        val decoder = RaptorQDecoder(k, t)
        // A random mix of source and repair symbols, like a camera that missed some of each.
        val wanted = k + extra
        val esis = LinkedHashSet<Int>()
        while (esis.size < wanted) {
            esis.add(if (rnd.nextDouble() < sourceShare) rnd.nextInt(k) else k + rnd.nextInt(k * 4 + 50))
        }
        val buffer = ByteArray(t)
        for (esi in esis) {
            encoder.encode(esi, buffer, 0)
            decoder.add(esi, buffer, 0)
        }
        val out = decoder.decode(decoder.snapshot()) ?: return false
        assertArrayEquals("decoded data must be exact (K=$k)", data, out)
        return true
    }

    @Test
    fun `recovers from exactly K symbols almost always`() {
        // RFC 6330 section 5.8: at most 1 failure in 100 with K' symbols. Allow statistical slack.
        for (k in listOf(10, 60, 300)) {
            val trials = 300
            val failures = (0 until trials).count { !trial(k, 16, extra = 0, seed = k * 1000 + it) }
            assertTrue("K=$k: $failures/$trials failures with exactly K symbols", failures <= trials * 3 / 100)
        }
    }

    @Test
    fun `recovers from K plus two symbols`() {
        for (k in listOf(1, 10, 60, 300, 1000)) {
            val trials = if (k >= 1000) 20 else 200
            val failures = (0 until trials).count { !trial(k, 16, extra = 2, seed = k * 7919 + it) }
            assertEquals("K=$k: failures with K+2 symbols", 0, failures)
        }
    }

    @Test
    fun `recovers from repair symbols alone`() {
        for (k in listOf(1, 20, 400)) {
            repeat(10) { assertTrue(trial(k, 32, extra = 2, seed = 42 + it, sourceShare = 0.0)) }
        }
    }

    @Test
    fun `a clean systematic pass needs no solving`() {
        val data = Random(5).nextBytes(10_000)
        val encoder = RaptorQEncoder(data, 100)
        val decoder = RaptorQDecoder(encoder.sourceSymbols, 100)
        val buffer = ByteArray(100)
        for (esi in 0 until encoder.sourceSymbols) {
            encoder.encode(esi, buffer, 0)
            decoder.add(esi, buffer, 0)
        }
        assertArrayEquals(data, decoder.decode(decoder.snapshot()))
    }

    @Test
    fun `too few symbols is not decodable and duplicates are refused`() {
        val encoder = RaptorQEncoder(Random(6).nextBytes(5_000), 50)
        val decoder = RaptorQDecoder(encoder.sourceSymbols, 50)
        val buffer = ByteArray(50)
        for (esi in 1 until encoder.sourceSymbols) {
            encoder.encode(esi, buffer, 0)
            assertTrue(decoder.add(esi, buffer, 0))
        }
        encoder.encode(1, buffer, 0)
        assertTrue(!decoder.add(1, buffer, 0))
        assertNull(decoder.decode(decoder.snapshot()))

        encoder.encode(encoder.sourceSymbols + 3, buffer, 0)
        decoder.add(encoder.sourceSymbols + 3, buffer, 0)
        encoder.encode(encoder.sourceSymbols + 9, buffer, 0)
        decoder.add(encoder.sourceSymbols + 9, buffer, 0)
        assertNotNull(decoder.decode(decoder.snapshot()))
    }
}
