package app.mosaicos.qourier.recv

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.core.content.FileProvider
import app.mosaicos.qourier.R
import java.io.File
import java.io.OutputStream

data class SavedFile(val uri: Uri, val displayPath: String, val mimeType: String)

/** Why a file could not be saved, as text to show the user. */
class SaveException(@param:StringRes val messageRes: Int) : Exception()

/**
 * Writes a received payload somewhere the user can actually get at it.
 *
 * On Android 10+ that means MediaStore Downloads (no permission needed). Below that, scoped
 * storage does not exist but WRITE_EXTERNAL_STORAGE would have to be requested at runtime, so
 * we use the app's own external directory instead and expose it through FileProvider -- the
 * user reaches it via the Share button rather than a file manager.
 */
object ReceivedFileStore {

    /** Saves [bytes] as [fileName], or under a default name if that is empty. */
    fun save(context: Context, fileName: String, bytes: ByteArray): SavedFile {
        val name = fileName.ifEmpty { context.getString(R.string.received_default_file_name) }
        val mime = guessMimeType(name)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToDownloads(context, name, bytes, mime)
        } else {
            saveToAppDir(context, name, bytes, mime)
        }
    }

    fun shareIntent(saved: SavedFile): Intent = Intent(Intent.ACTION_SEND).apply {
        type = saved.mimeType
        putExtra(Intent.EXTRA_STREAM, saved.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun openIntent(saved: SavedFile): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(saved.uri, saved.mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun saveToDownloads(
        context: Context,
        name: String,
        bytes: ByteArray,
        mime: String
    ): SavedFile {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/QourieR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: throw SaveException(R.string.error_save_create)

        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw SaveException(R.string.error_save_open)

            // Until this goes through, no other app can see the file.
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) < 1) throw SaveException(R.string.error_save)
        } catch (t: Throwable) {
            // Best effort: a failing cleanup must not hide the reason the save failed.
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }

        val stored = storedName(resolver, uri) ?: name
        return SavedFile(uri, context.getString(R.string.received_path_downloads, stored), mime)
    }

    /** The name MediaStore gave the file: "photo (1).jpg" if there was a "photo.jpg" already. */
    private fun storedName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun saveToAppDir(
        context: Context,
        name: String,
        bytes: ByteArray,
        mime: String
    ): SavedFile {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "received")
        if (!dir.exists()) dir.mkdirs()
        val target = writeWhole(dir, name) { it.write(bytes) }
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            target
        )
        return SavedFile(uri, target.absolutePath, mime)
    }

    /**
     * Creates [name] in [dir] with what [write] puts out, or under a free name close to it. Written
     * next to it first, so a failure -- the disk is full, say -- leaves nothing behind.
     */
    internal fun writeWhole(dir: File, name: String, write: (OutputStream) -> Unit): File {
        val partial = File.createTempFile("saving", null, dir)
        try {
            partial.outputStream().use(write)
            val target = uniqueFile(dir, name)
            if (!partial.renameTo(target)) throw SaveException(R.string.error_save)
            return target
        } catch (t: Throwable) {
            partial.delete()
            throw t
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (true) {
            val suffix = if (ext.isEmpty()) "" else ".$ext"
            val next = File(dir, "$stem ($i)$suffix")
            if (!next.exists()) return next
            i++
        }
    }

    private fun guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }
}
