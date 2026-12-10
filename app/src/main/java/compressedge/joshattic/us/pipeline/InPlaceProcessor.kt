package compressedge.joshattic.us.pipeline

import android.content.Context
import android.util.Log
import compressedge.joshattic.us.media.VideoTech
import compressedge.joshattic.us.mp4.Mp4TimePatcher
import java.io.File

/**
 * Completes an in-place replacement on the already-encoded temp file:
 * size gate -> metadata patch -> verification -> atomic swap -> MediaStore rescan/verify.
 *
 * The original is only deleted after every gate passed. Anything unexpected rolls the
 * original back (and rescans it) so the user never ends up with a half-replaced file.
 */
object InPlaceProcessor {

    data class Request(
        val source: File,
        val temp: File,
        val sourceTech: VideoTech,
        /** display width/height (rotation applied) */
        val expectedWidth: Int,
        val expectedHeight: Int,
        /** rotation that must be present in the output container, or -1 to skip */
        val expectedRotation: Int,
        val expectedTenBit: Boolean,
        val expectedHdr: Boolean,
        val toneMappedSdr: Boolean,
    )

    sealed class Result {
        data class Replaced(val size: Long, val encoder: String?) : Result()
        data class Skipped(val reason: String) : Result()
        data class Failed(val message: String, val log: String?) : Result()
    }

    private val timeStore = NioTimeStore()
    private val replacer = SafeReplacer(timeStore, OsRenamer())
    private val verifier = VideoVerifier()
    private val media = MediaStoreSupport()
    private val trash = TrashJanitor()

    fun replace(context: Context, request: Request, encoderName: String?): Result {
        val source = request.source
        val temp = request.temp
        if (!source.isFile) return Result.Failed("source missing: ${source.absolutePath}", null)
        if (!temp.isFile || temp.length() <= 0L) return Result.Failed("temp missing: ${temp.absolutePath}", null)
        if (temp.parentFile?.absolutePath != source.parentFile?.absolutePath) {
            return Result.Failed("temp is not in the source directory", null)
        }
        if (temp.length() >= source.length()) {
            runCatching { temp.delete() }
            return Result.Skipped("Compressed file is not smaller (${temp.length()} >= ${source.length()})")
        }

        val times = timeStore.read(source.absolutePath)
        val row = runCatching { media.query(context.contentResolver, source.absolutePath) }.getOrNull()
        var backup: File? = null
        var swapped = false
        var moved = false

        try {
            val patch = Mp4TimePatcher.patch(temp, source, copyUdta = true, copyColorBoxes = !request.toneMappedSdr)
            if (request.toneMappedSdr) Mp4TimePatcher.forceBt709(temp)
            Log.i(
                "CEInPlace",
                "patched ${source.name}: boxes=${patch.patchedBoxes} inserted=${patch.insertedBoxes} " +
                    "moov=${patch.oldMoovSize}->${patch.newMoovSize} toneMapped=${request.toneMappedSdr}"
            )

            val verification = verifier.verify(
                source = source,
                target = temp,
                sourceTech = request.sourceTech,
                expectedWidth = request.expectedWidth,
                expectedHeight = request.expectedHeight,
                expectedRotation = request.expectedRotation,
                expectedTenBit = request.expectedTenBit,
                expectedHdr = request.expectedHdr,
                requireSmaller = true,
            )
            if (!verification.ok) {
                Log.w("CEInPlace", "verify failed for ${source.name}: ${verification.problems}")
                return Result.Failed(
                    "Verification failed: ${verification.problems.joinToString("; ")}",
                    verification.problems.joinToString("; "),
                )
            }

            val swap = replacer.swap(source, temp, times)
            if (!swap.ok) return Result.Failed("Atomic swap failed: ${swap.error}", swap.error)
            backup = swap.backup
            swapped = true
            moved = true

            val newRow = runCatching { media.rescanAndQuery(context, source.absolutePath, 15_000) }.getOrNull()
            val problems = ArrayList<String>()
            if (row != null) {
                if (newRow == null) {
                    problems += "MediaStore row missing after rescan"
                } else {
                    val oldTaken = row.dateTaken
                    if (oldTaken != null && newRow.dateTaken != oldTaken) {
                        problems += "datetaken ${newRow.dateTaken} != $oldTaken"
                    }
                    val oldModified = row.dateModified
                    if (oldModified != null && newRow.dateModified != oldModified) {
                        problems += "date_modified ${newRow.dateModified} != $oldModified"
                    }
                }
            }

            val after = timeStore.read(source.absolutePath)
            if (after.mtimeNs != times.mtimeNs) {
                problems += "mtime drift after replace (${after.mtimeNs} vs ${times.mtimeNs})"
            }
            Log.i(
                "CEInPlace",
                "post-swap ${source.name}: mtime=${times.mtimeNs} row datetaken=${newRow?.dateTaken} " +
                    "(was ${row?.dateTaken}) date_modified=${newRow?.dateModified} " +
                    "(was ${row?.dateModified}) problems=$problems"
            )

            if (problems.isNotEmpty()) {
                replacer.rollback(backup, source)
                swapped = false
                moved = false
                runCatching { media.rescanAndQuery(context, source.absolutePath, 15_000) }
                return Result.Failed("Post-replace metadata check failed: ${problems.joinToString("; ")}", problems.joinToString("; "))
            }

            replacer.commit(backup)
            backup = null
            swapped = false
            moved = false
            val purged = runCatching {
                trash.purge(context.contentResolver, source.absolutePath, times.mtimeNs / 1_000_000L - 10_000L)
            }.getOrNull()
            val log = buildString {
                append("replaced ${source.name} -> ${source.length()} bytes")
                if (encoderName != null) append(", encoder=$encoderName")
                if (purged != null) append(", trashPurged=${purged.purgedFiles}")
                verification.targetTech?.bitDepth?.let { append(", bitDepth=$it") }
            }
            Log.i("CEInPlace", log)
            return Result.Replaced(source.length(), encoderName)
        } catch (t: Throwable) {
            if (swapped) {
                replacer.rollback(backup, source)
                runCatching { media.rescanAndQuery(context, source.absolutePath, 10_000) }
            }
            return Result.Failed(t.message ?: t.javaClass.simpleName, t.stackTraceToString())
        } finally {
            runCatching { temp.delete() }
            if (backup != null && backup!!.exists()) {
                runCatching { trash.purge(context.contentResolver, source.absolutePath, System.currentTimeMillis() - 120_000L) }
            }
        }
    }
}
