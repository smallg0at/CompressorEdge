package compressedge.joshattic.us.pipeline

import compressedge.joshattic.us.media.MediaProbe
import java.io.File

/**
 * Cleans leftovers from a killed run. Only the directories that are about to be
 * processed are scanned, so this stays cheap even with a huge library.
 *
 * - .tmp  : incomplete encode, always deleted.
 * - .bak  : old original. If the source exists and still decodes, the new file
 *           won; otherwise the backup is restored over it.
 */
object CrashRecovery {

    data class Result(val tempsDeleted: Int, val backupsKept: Int, val backupsRestored: Int)

    fun cleanupDirs(dirs: Collection<File>, log: (String) -> Unit = {}): Result {
        var temps = 0
        var kept = 0
        var restored = 0
        for (dir in dirs.distinctBy { it.absolutePath }) {
            if (!dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!f.isFile) continue
                when {
                    f.name.endsWith(".compressedge.tmp") -> {
                        if (f.delete()) { temps++; log("cleaned temp ${f.name}") }
                    }
                    f.name.startsWith(".") && f.name.endsWith(".compressedge.bak") -> {
                        val sourceName = f.name.removePrefix(".").removeSuffix(".compressedge.bak")
                        val source = File(dir, sourceName)
                        if (!source.exists()) {
                            if (f.renameTo(source)) { restored++; log("restored backup ${source.name}") }
                            continue
                        }
                        val tech = MediaProbe.probe(source.absolutePath)
                        if (tech != null) {
                            if (f.delete()) { kept++; log("discarded stale backup ${f.name}") }
                        } else if (f.renameTo(source)) {
                            restored++
                            log("source unreadable, restored backup ${source.name}")
                        }
                    }
                }
            }
        }
        return Result(temps, kept, restored)
    }
}


