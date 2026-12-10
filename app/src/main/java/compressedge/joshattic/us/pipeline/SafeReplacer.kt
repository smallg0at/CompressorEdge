package compressedge.joshattic.us.pipeline

import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant

data class FileTimes(val mtimeNs: Long, val atimeNs: Long)

interface TimeStore {
    fun read(path: String): FileTimes
    fun write(path: String, times: FileTimes): Boolean
    /** Copies both timestamps from [from] to [to] with full nanosecond precision. */
    fun copyTimes(from: String, to: String): Boolean
}

interface AtomicRenamer {
    fun rename(from: String, to: String): Boolean
}

/** Nanosecond timestamps via java.nio (Linux utimensat underneath). */
class NioTimeStore : TimeStore {
    override fun read(path: String): FileTimes {
        val f = File(path)
        return try {
            // java.nio's FileTime on Android/FUSE truncates to seconds; struct stat
            // carries the real nanosecond fields.
            val st = Os.stat(path)
            FileTimes(
                st.st_mtim.tv_sec * 1_000_000_000L + st.st_mtim.tv_nsec,
                st.st_atim.tv_sec * 1_000_000_000L + st.st_atim.tv_nsec,
            )
        } catch (t: Throwable) {
            val ms = f.lastModified()
            FileTimes(ms * 1_000_000L, ms * 1_000_000L)
        }
    }

    override fun write(path: String, times: FileTimes): Boolean {
        val p = File(path).toPath()
        return try {
            val m = FileTime.from(instant(times.mtimeNs))
            val a = FileTime.from(instant(times.atimeNs))
            // setAttribute("unix:lastModifiedTime") goes through utimensat with
            // nanoseconds; setLastModifiedTime can collapse to whole seconds on FUSE.
            Files.setAttribute(p, "unix:lastModifiedTime", m)
            runCatching { Files.setAttribute(p, "unix:lastAccessTime", a) }
            true
        } catch (t: Throwable) {
            File(path).setLastModified(times.mtimeNs / 1_000_000L)
        }
    }

    /**
     * On this Xiaomi FUSE mount `Files.setAttribute("unix:lastModifiedTime")` silently
     * truncates to whole seconds, while toybox `touch -r` (a direct utimensat) keeps the
     * nanoseconds. This is the only path that passes the exact-match gate on the device.
     */
    override fun copyTimes(from: String, to: String): Boolean = runCatching {
        val touch = File("/system/bin/touch").takeIf { it.exists() }?.absolutePath ?: "touch"
        val process = ProcessBuilder(touch, "-r", from, to)
            .redirectErrorStream(true)
            .start()
        process.inputStream.readBytes()
        process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    private fun nanos(i: Instant): Long = i.epochSecond * 1_000_000_000L + i.nano
    private fun instant(ns: Long): Instant {
        var sec = ns / 1_000_000_000L
        var nano = ns % 1_000_000_000L
        if (nano < 0) { nano += 1_000_000_000L; sec -= 1 }
        return Instant.ofEpochSecond(sec, nano)
    }
}

/** rename(2) inside the same directory: atomic replacement of the original. */
class OsRenamer : AtomicRenamer {
    override fun rename(from: String, to: String): Boolean {
        return try {
            Os.rename(from, to)
            true
        } catch (t: Throwable) {
            File(from).renameTo(File(to))
        }
    }
}

/**
 * Replacement with a rollback window:
 *   source -> backup, temp -> source, verify timestamps, caller updates
 *   MediaStore, then commit(backup) deletes the old copy.
 * If anything fails before commit, rollback(backup) puts the original back.
 */
class SafeReplacer(
    private val timeStore: TimeStore = NioTimeStore(),
    private val renamer: AtomicRenamer = OsRenamer(),
) {
    data class SwapResult(
        val ok: Boolean,
        val backup: File? = null,
        val error: String? = null,
        val timesPreserved: Boolean = false,
    )

    fun captureTimes(source: File): FileTimes = timeStore.read(source.absolutePath)

    fun swap(source: File, temp: File, times: FileTimes): SwapResult {
        if (!temp.exists() || temp.length() <= 0) return SwapResult(false, error = "temp missing")
        if (temp.parentFile?.absolutePath != source.parentFile?.absolutePath) {
            return SwapResult(false, error = "temp not in the same directory")
        }
        val backup = File(source.parentFile, ".${source.name}.compressedge.bak")
        if (backup.exists()) backup.delete()

        if (!timeStore.copyTimes(source.absolutePath, temp.absolutePath) &&
            !timeStore.write(temp.absolutePath, times)
        ) {
            return SwapResult(false, error = "cannot write source timestamps to temp")
        }
        val written = timeStore.read(temp.absolutePath)
        if (written.mtimeNs != times.mtimeNs) {
            return SwapResult(false, error = "timestamp write not exact (${written.mtimeNs} vs ${times.mtimeNs})")
        }

        if (!renamer.rename(source.absolutePath, backup.absolutePath)) {
            return SwapResult(false, error = "cannot move original aside")
        }
        if (!renamer.rename(temp.absolutePath, source.absolutePath)) {
            renamer.rename(backup.absolutePath, source.absolutePath)
            return SwapResult(false, error = "cannot move temp into place")
        }

        if (!timeStore.copyTimes(backup.absolutePath, source.absolutePath) &&
            !timeStore.write(source.absolutePath, times)
        ) {
            restore(backup, source)
            return SwapResult(false, error = "cannot restore timestamps on replaced file")
        }
        val after = timeStore.read(source.absolutePath)
        if (after.mtimeNs != times.mtimeNs) {
            restore(backup, source)
            return SwapResult(false, error = "mtime mismatch after replace (${after.mtimeNs} vs ${times.mtimeNs})")
        }
        return SwapResult(true, backup, timesPreserved = true)
    }

    fun commit(backup: File?): Boolean {
        if (backup == null || !backup.exists()) return true
        return backup.delete()
    }

    fun rollback(backup: File?, source: File) {
        if (backup == null || !backup.exists()) return
        restore(backup, source)
    }

    private fun restore(backup: File, source: File) {
        runCatching { renamer.rename(backup.absolutePath, source.absolutePath) }
    }
}


