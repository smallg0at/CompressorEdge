package compressedge.joshattic.us.pipeline

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import compressedge.joshattic.us.media.MediaProbe
import compressedge.joshattic.us.media.VideoTech
import java.io.File
import kotlin.math.abs

/**
 * Verification gate that runs on the temp file BEFORE the original is touched.
 * Any problem here means "keep the original".
 */
class VideoVerifier {

    data class Result(
        val ok: Boolean,
        val problems: List<String>,
        val durationUs: Long = 0,
        val width: Int = 0,
        val height: Int = 0,
        val rotation: Int = 0,
        val sizeBytes: Long = 0,
        val firstFrameOk: Boolean = false,
        val lastFrameOk: Boolean = false,
        val targetTech: VideoTech? = null,
    )

    /**
     * @param expectedWidth display width (rotation already applied)
     * @param expectedHeight display height (rotation already applied)
     * @param expectedRotation rotation in the output container, or -1 to skip this check
     * @param expectedTenBit whether the output must still carry a 10-bit stream
     * @param expectedHdr whether the output must still carry the source HDR tags
     * @param requireSmaller in-place replacement must never grow the file
     */
    fun verify(
        source: File,
        target: File,
        sourceTech: VideoTech,
        expectedWidth: Int,
        expectedHeight: Int,
        expectedRotation: Int,
        expectedTenBit: Boolean,
        expectedHdr: Boolean,
        requireSmaller: Boolean = true,
    ): Result {
        val problems = ArrayList<String>()
        if (!target.exists() || target.length() <= 0L) {
            return Result(false, listOf("output missing or empty"))
        }
        if (requireSmaller && target.length() >= source.length()) {
            problems += "output not smaller (${target.length()} >= ${source.length()})"
        }

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(target.absolutePath)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
            if (durationMs <= 0) problems += "duration unreadable"

            val srcDurationMs = sourceTech.durationUs / 1000
            if (durationMs > 0 && srcDurationMs > 0 && abs(durationMs - srcDurationMs) > 1500) {
                problems += "duration drift ${abs(durationMs - srcDurationMs)}ms > 1500ms"
            }

            val first = frameAt(mmr, 0)
            val last = frameAt(mmr, ((durationMs - 1000L).coerceAtLeast(0L)) * 1000L)
            if (first == null) problems += "first frame not decodable"
            if (last == null) problems += "last second not decodable"

            var targetTech: VideoTech? = null
            runCatching {
                val tech = MediaProbe.probeOrThrow(target.absolutePath)
                targetTech = tech
                if (expectedWidth > 0 && expectedHeight > 0) {
                    if (tech.displayWidth != expectedWidth || tech.displayHeight != expectedHeight) {
                        problems +=
                            "resolution ${tech.displayWidth}x${tech.displayHeight} != expected " +
                            "${expectedWidth}x$expectedHeight"
                    }
                }
                if (expectedRotation >= 0 && tech.rotation != expectedRotation) {
                    problems += "rotation ${tech.rotation} != expected $expectedRotation"
                }
                if (expectedTenBit && !tech.isTenBit) {
                    problems += "10-bit source became ${tech.bitDepth}-bit"
                }
                if (sourceTech.isHdr) {
                    if (expectedHdr) {
                        if (sourceTech.colorTransfer != tech.colorTransfer) {
                            problems += "transfer ${tech.colorTransfer} != ${sourceTech.colorTransfer}"
                        }
                        if (sourceTech.colorStandard != tech.colorStandard) {
                            problems += "primaries ${tech.colorStandard} != ${sourceTech.colorStandard}"
                        }
                        if (sourceTech.colorRange != tech.colorRange) {
                            problems += "range ${tech.colorRange} != ${sourceTech.colorRange}"
                        }
                        if (!tech.isHdr) problems += "output is not HDR any more"
                    } else if (tech.isHdr) {
                        problems += "expected SDR output but the colour tags are still HDR"
                    }
                }
            }.onFailure { problems += "output probe failed: ${it.message}" }

            if (sourceTech.audioMime != null) {
                val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
                if (!hasAudio) problems += "audio track lost"
            }

            return Result(
                ok = problems.isEmpty(),
                problems = problems,
                durationUs = durationMs * 1000,
                width = targetTech?.displayWidth ?: 0,
                height = targetTech?.displayHeight ?: 0,
                rotation = targetTech?.rotation ?: 0,
                sizeBytes = target.length(),
                firstFrameOk = first != null,
                lastFrameOk = last != null,
                targetTech = targetTech,
            )
        } catch (e: Exception) {
            problems += "retriever failed: ${e.message}"
            return Result(false, problems, sizeBytes = target.length())
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun frameAt(mmr: MediaMetadataRetriever, timeUs: Long): Bitmap? =
        runCatching {
            mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull()
}
