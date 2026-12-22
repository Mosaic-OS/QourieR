package app.mosaicos.qourier.recv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Saving to the app's own folder, as on Android 7 to 9. */
class ReceivedFileStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val names get() = folder.root.list()!!.sorted()

    @Test
    fun `a name that is taken gets a number`() {
        for (i in 0..2) ReceivedFileStore.writeWhole(folder.root, "photo.jpg") { it.write(i) }
        assertEquals(listOf("photo (1).jpg", "photo (2).jpg", "photo.jpg"), names)
        assertArrayEquals(byteArrayOf(0), folder.root.resolve("photo.jpg").readBytes())
        assertArrayEquals(byteArrayOf(2), folder.root.resolve("photo (2).jpg").readBytes())
    }

    @Test
    fun `a failed save leaves nothing behind, and the retry gets the name`() {
        assertThrows(IOException::class.java) {
            ReceivedFileStore.writeWhole(folder.root, "photo.jpg") {
                it.write(ByteArray(1_000))
                throw IOException("No space left on device")
            }
        }
        assertEquals(emptyList<String>(), names)

        ReceivedFileStore.writeWhole(folder.root, "photo.jpg") { it.write(ByteArray(1_000)) }
        assertEquals(listOf("photo.jpg"), names)
    }
}
