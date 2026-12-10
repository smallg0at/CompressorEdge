package compressedge.joshattic.us.pipeline

import android.content.ContentResolver
import android.provider.MediaStore
import java.io.File

/**
 * On this device a provider-mediated delete can land in /sdcard/DCIM/.globalTrash
 * instead of freeing space. After every replacement we purge any trashed row/file
 * that carries the replaced name (or the temp name) inside the recent window.
 */
class TrashJanitor {

    data class Result(val purgedFiles: Int, val bytesFreed: Long)

    fun purge(resolver: ContentResolver, replacedPath: String, windowStartMs: Long): Result {
        val source = File(replacedPath)
        val dir = source.parentFile
        val names = setOf(
            source.name,
            "." + source.name + ".compressedge.tmp",
            "." + source.name + ".compressedge.bak",
            source.name + ".compressedge.tmp",
        )
        var files = 0
        var bytes = 0L

        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
        )
        val placeholders = names.joinToString(" OR ") { "${MediaStore.Files.FileColumns.DISPLAY_NAME}=?" }
        val selection = if (android.os.Build.VERSION.SDK_INT >= 30) {
            "($placeholders) AND ${MediaStore.MediaColumns.IS_TRASHED}!=0 AND ${MediaStore.MediaColumns.DATE_MODIFIED}>=?"
        } else {
            "$placeholders AND ${MediaStore.Files.FileColumns.DATE_MODIFIED}>=?"
        }
        val args = (names.toList() + (windowStartMs / 1000).toString()).toTypedArray()
        runCatching {
            resolver.query(filesUri, projection, selection, args, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val data = c.getString(1)
                    if (data != null) {
                        val f = File(data)
                        val len = f.length()
                        if (f.exists() && f.delete()) { files++; bytes += len }
                    }
                    resolver.delete(
                        android.content.ContentUris.withAppendedId(filesUri, id),
                        null,
                        null,
                    )
                }
            }
        }

        // FUSE can keep the entry but fail to unlink; walk the trash roots too.
        val roots = listOf(
            File("/storage/emulated/0/DCIM/.globalTrash"),
            File("/storage/emulated/0/Download/.globalTrash"),
            File("/storage/emulated/0/Movies/.globalTrash"),
            File("/storage/emulated/0/.globalTrash"),
            File("/storage/emulated/0/Pictures/.globalTrash"),
        )
        for (root in roots) {
            if (!root.isDirectory) continue
            root.walkTopDown().forEach { f ->
                if (f.isFile && f.name in names && f.lastModified() >= windowStartMs) {
                    val len = f.length()
                    if (f.delete()) { files++; bytes += len }
                }
            }
        }
        // Also drop an empty per-file trash folder next to the original.
        if (dir != null) {
            File(dir, ".globalTrash").takeIf { it.isDirectory }?.walkBottomUp()?.forEach { f ->
                if (f != dir && f.isDirectory && f.list()?.isEmpty() == true) runCatching { f.delete() }
            }
        }
        return Result(files, bytes)
    }
}



