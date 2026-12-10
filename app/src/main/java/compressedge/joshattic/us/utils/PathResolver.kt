package compressedge.joshattic.us.utils

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import java.io.File

/**
 * Resolves a SAF / Photo Picker / MediaStore content URI to the real file path on shared
 * storage, which the in-place replacement needs for an atomic same-directory rename and for
 * nanosecond timestamps. Requires "all files access"; returns null when the file does not
 * live on shared storage (for example a file inside another app's sandbox).
 */
object PathResolver {

    fun resolve(context: Context, uri: Uri): File? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it) }?.takeIf { it.isFile }
        }
        if (uri.scheme != "content") return null

        // 1. Photo Picker URI -> MediaStore URI (Android 13+).
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()?.let { mediaUri ->
                if (mediaUri != uri) {
                    resolveMediaStoreId(context, mediaUri)?.let { return it }
                }
            }
        }

        // 2. MediaDocumentsProvider URI ("video:123", "image:123").
        if (uri.authority == "com.android.providers.media.documents") {
            runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()?.let { docId ->
                val id = docId.substringAfter(':').toLongOrNull()
                if (id != null) {
                    queryVideoById(context, id)?.let { return it }
                }
            }
        }

        // 3. DownloadsProvider "raw:" path or "msf:" id.
        if (uri.authority == "com.android.providers.downloads.documents") {
            runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()?.let { docId ->
                if (docId.startsWith("raw:")) {
                    File(docId.removePrefix("raw:")).takeIf { it.isFile }?.let { return it }
                }
            }
        }

        // 4. Direct MediaStore URI.
        resolveMediaStoreId(context, uri)?.let { return it }

        // 5. File descriptor -> /proc/self/fd -> real path.
        resolveViaFd(context, uri)?.let { return it }

        // 6. Last resort: unique MediaStore match by display name + size.
        resolveByNameAndSize(context, uri)?.let { return it }

        return null
    }

    private fun resolveMediaStoreId(context: Context, uri: Uri): File? {
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return null
        return queryVideoById(context, id)
    }

    private fun queryVideoById(context: Context, id: Long): File? {
        val projection = arrayOf(
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.DISPLAY_NAME,
        )
        // The DATA column is rejected for some callers on API 36; probe it separately.
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media._ID}=?",
                arrayOf(id.toString()),
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val data = runCatching { c.getString(0) }.getOrNull()
                    if (!data.isNullOrBlank()) {
                        File(data).takeIf { it.isFile }?.let { return it }
                    }
                    c.getString(1)?.let { rel ->
                        c.getString(2)?.let { name ->
                            buildSharedPath(rel, name)?.takeIf { it.isFile }?.let { return it }
                        }
                    }
                }
            }
        }
        // Without DATA: relative_path + display_name.
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DISPLAY_NAME),
                "${MediaStore.Video.Media._ID}=?",
                arrayOf(id.toString()),
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    buildSharedPath(c.getString(0), c.getString(1))?.takeIf { it.isFile }?.let { return it }
                }
            }
        }
        return null
    }

    private fun resolveByNameAndSize(context: Context, uri: Uri): File? {
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        name = c.getString(0)
                        size = if (c.isNull(1)) -1L else c.getLong(1)
                    }
                }
        }
        if (name.isNullOrBlank()) return null

        val matches = ArrayList<File>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.DISPLAY_NAME),
                "${MediaStore.Video.Media.DISPLAY_NAME}=?",
                arrayOf(name),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    buildSharedPath(c.getString(0), c.getString(1))?.let { matches.add(it) }
                }
            }
        }
        val present = matches.filter { it.isFile }
        if (present.size == 1) {
            val f = present.first()
            if (size < 0 || kotlin.math.abs(f.length() - size) <= 4096) return f
        }
        return null
    }

    private fun buildSharedPath(relativePath: String?, displayName: String?): File? {
        if (relativePath.isNullOrBlank() || displayName.isNullOrBlank()) return null
        val root = Environment.getExternalStorageDirectory().absolutePath
        return File(root, relativePath.trimStart('/') + displayName)
    }

    fun resolveViaFd(context: Context, uri: Uri): File? {
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            val link = Os.readlink("/proc/self/fd/${pfd.fd}") ?: return null
            val path = link.substringBefore(" (deleted)").substringBefore(" (deleted")
            File(path).takeIf { it.isFile && it.canRead() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { pfd?.close() }
        }
    }
}
