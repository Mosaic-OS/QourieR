package app.mosaicos.qourier.send

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.InflaterInputStream
import kotlin.random.Random

class SendSessionTest {

    @Test
    fun `deflate is used when it saves at least three percent, at any size`() {
        // 22.2 million bytes is just past the point where size * 97 overflows an Int.
        for (size in listOf(100_000, 22_100_000, 22_200_000, SendSession.MAX_FILE_MEGABYTES * 1024 * 1024)) {
            val limit = (size * 97L / 100).toInt() // 100,000 -> exactly 97,000
            assertTrue("$size, halved", SendSession.deflatePays(size, size / 2))
            assertTrue("$size, just enough", SendSession.deflatePays(size, limit))
            assertFalse("$size, not quite", SendSession.deflatePays(size, limit + 1))
            assertFalse("$size, grew", SendSession.deflatePays(size, size + 100))
        }
    }

    @Test
    fun `compressed pieces join up to one deflate stream of the input`() {
        // Half noise, so the output runs to several pieces.
        val noise = Random(1).nextBytes(1_000_000)
        val input = ByteArray(noise.size) { if (it % 2 == 0) 0 else noise[it] }
        val pieces = SendSession.deflate(input)
        assertNotNull(pieces)
        assertTrue("${pieces!!.size} pieces", pieces.size > 3)

        val joined = SendSession.join(pieces)
        assertTrue(SendSession.deflatePays(input.size, joined.size))
        assertArrayEquals(input, InflaterInputStream(joined.inputStream()).use { it.readBytes() })
    }

    @Test
    fun `input that does not shrink is not compressed`() {
        assertNull(SendSession.deflate(Random(1).nextBytes(500_000)))
        assertNull(SendSession.deflate(ByteArray(1)))
    }
}
