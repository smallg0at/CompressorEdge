package compressedge.joshattic.us.pipeline

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Captures and verifies the MediaStore row across an in-place replacement.
 *
 * Android 16 hides the `data` column from some callers and rejects updates to
 * `datetaken`; the replacement flow therefore never calls [ContentResolver.update].
 * It relies on a media scan rebuilding the row from the MP4 `creation_time` plus the
 * restored file mtime, and only *verifies* the result here.
 */
class MediaStoreSupport {

    data class Row(
        val id: Long,
        val dateTaken: Long?,
        val dateModified: Long?,
        val size: Long?,
        val durationMs: Long?,
        val displayName: String?,
        val relativePath: String?,
        val data: String?,
    )

    private val projection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DATE_TAKEN,
        MediaStore.Video.Media.DATE_MODIFIED,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.RELATIVE_PATH,
    )

    fun query(resolver: ContentResolver, path: String): Row? {
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
        queryByData(resolver, canonical)?.let { return it }
        val file = File(canonical)
        val dir = file.parentFile ?: return null
        val rel = relativePathOf(dir) ?: return null
        return queryByLocation(resolver, file.name, rel)
    }

    private fun rowFromCursor(cursor: android.database.Cursor, data: String?): Row = Row(
        id = cursor.getLong(0),
        dateTaken = if (cursor.isNull(1)) null else cursor.getLong(1),
        dateModified = if (cursor.isNull(2)) null else cursor.getLong(2),
        size = if (cursor.isNull(3)) null else cursor.getLong(3),
        durationMs = if (cursor.isNull(4)) null else cursor.getLong(4),
        displayName = cursor.getString(5),
        relativePath = cursor.getString(6),
        data = data,
    )

    private fun queryByData(resolver: ContentResolver, canonical: String): Row? = runCatching {
        val withData = projection + MediaStore.Video.Media.DATA
        resolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            withData,
            "${MediaStore.Video.Media.DATA}=?",
            arrayOf(canonical),
            null,
        )?.use { c ->
            if (c.moveToFirst()) rowFromCursor(c, c.getString(7)) else null
        }
    }.getOrNull()

    private fun queryByLocation(resolver: ContentResolver, name: String, relativePath: String): Row? =
        runCatching {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media.DISPLAY_NAME}=? AND ${MediaStore.Video.Media.RELATIVE_PATH}=?",
                arrayOf(name, relativePath),
                null,
            )?.use { c ->
                if (c.moveToFirst()) rowFromCursor(c, null) else null
            }
        }.getOrNull()

    /**
     * Scans the replaced file and waits for MediaProvider to (re)build the row.
     * Returns the freshest row, or null when the provider never produced one.
     */
    fun rescanAndQuery(context: Context, path: String, timeoutMs: Long = 15_000): Row? {
        val latch = CountDownLatch(1)
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> latch.countDown() }
        }
        runCatching { latch.await(timeoutMs.coerceAtMost(5_000), TimeUnit.MILLISECONDS) }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val row = runCatching { query(context.contentResolver, path) }.getOrNull()
            if (row != null) return row
            Thread.sleep(500)
        }
        return null
    }

    private fun relativePathOf(dir: File): String? {
        val root = Environment.getExternalStorageDirectory().absolutePath
        val p = dir.absolutePath
        if (!p.startsWith(root)) return null
        var rel = p.removePrefix(root).trimStart('/')
        if (rel.isEmpty()) return null
        if (!rel.endsWith("/")) rel += "/"
        return rel
    }

    fun mediaUriFor(id: Long): Uri =
        android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
}
