package compressedge.joshattic.us.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import compressedge.joshattic.us.mp4.Mp4TimePatcher
import java.io.File

/** Everything the policy and the pipeline need to know about a source video. */
data class VideoTech(
    val mime: String,
    val codecName: String,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val durationUs: Long,
    val bitrate: Int,
    val bitDepth: Int,
    val profile: Int,
    val level: Int,
    val colorStandard: Int,
    val colorTransfer: Int,
    val colorRange: Int,
    val frameRate: Float,
    val hasHdrStatic: Boolean,
    val audioMime: String?,
    val audioBitrate: Int,
    val audioSampleRate: Int,
    val audioChannels: Int,
) {
    val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
    val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
    val isHevc: Boolean get() = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
    val isAvc: Boolean get() = mime == MediaFormat.MIMETYPE_VIDEO_AVC
    val isTenBit: Boolean get() = bitDepth > 8
    val isHdr: Boolean
        get() = colorTransfer == MediaFormat.COLOR_TRANSFER_HLG ||
            colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
            (colorStandard == MediaFormat.COLOR_STANDARD_BT2020 && bitDepth > 8)
}

object MediaProbe {

    fun probe(path: String): VideoTech? = runCatching { probeOrThrow(path) }.getOrNull()

    fun probeUri(context: Context, uri: Uri): VideoTech? = runCatching { probeUriOrThrow(context, uri) }.getOrNull()

    fun probeOrThrow(path: String): VideoTech {
        val file = File(path)
        if (!file.isFile) throw IllegalArgumentException("not a file: $path")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            return parse(extractor, file)
        } finally {
            extractor.release()
        }
    }

    fun probeUriOrThrow(context: Context, uri: Uri): VideoTech {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            return parse(extractor, null)
        } finally {
            extractor.release()
        }
    }

    private fun parse(extractor: MediaExtractor, fileForColrFallback: File?): VideoTech {
        var videoFormat: MediaFormat? = null
        var videoTrack = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoFormat == null) {
                videoFormat = f
                videoTrack = i
            } else if (mime.startsWith("audio/") && audioFormat == null) {
                audioFormat = f
            }
        }
        val vf = videoFormat ?: throw IllegalArgumentException("no video track")
        val mime = vf.getString(MediaFormat.KEY_MIME) ?: ""
        val codecName = runCatching { vf.getString(MediaFormat.KEY_CODECS_STRING) }.getOrNull()
            ?: runCatching { extractor.getTrackFormat(videoTrack).getString("codec-name") }.getOrNull()
            ?: ""
        val width = vf.intOr(MediaFormat.KEY_WIDTH, 0)
        val height = vf.intOr(MediaFormat.KEY_HEIGHT, 0)
        val rotation = ((vf.intOr(MediaFormat.KEY_ROTATION, 0) % 360) + 360) % 360
        val durationUs = vf.longOr(MediaFormat.KEY_DURATION, 0L)
        val bitrate = vf.intOr(MediaFormat.KEY_BIT_RATE, 0)
        val frameRate = vf.floatOr(MediaFormat.KEY_FRAME_RATE, 0f)
        val profile = vf.intOr(MediaFormat.KEY_PROFILE, 0)
        val level = vf.intOr(MediaFormat.KEY_LEVEL, 0)

        var bitDepth = 8
        val csd0 = vf.byteBuffer("csd-0")
        if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && csd0 != null) {
            bitDepth = hevcBitDepth(csd0) ?: bitDepth
        }
        if (bitDepth == 8 && isTenBitProfile(mime, profile)) bitDepth = 10

        var colorStandard = vf.intOr(MediaFormat.KEY_COLOR_STANDARD, 0)
        var colorTransfer = vf.intOr(MediaFormat.KEY_COLOR_TRANSFER, 0)
        var colorRange = vf.intOr(MediaFormat.KEY_COLOR_RANGE, 0)
        val hasHdrStatic = vf.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)

        // Some muxers put colour information only in the colr box; read it as a fallback.
        if ((colorTransfer == 0 || colorStandard == 0) && fileForColrFallback != null) {
            val meta = runCatching { Mp4TimePatcher.readMetadata(fileForColrFallback) }.getOrNull()
            val colr = meta?.colorBoxes?.get("colr")
            if (colr != null && colr.size >= 10) {
                val type = String(colr, 0, 4, Charsets.ISO_8859_1)
                if (type == "nclx" || type == "nclc") {
                    if (colorStandard == 0) colorStandard = u16(colr, 4)
                    if (colorTransfer == 0) colorTransfer = u16(colr, 6)
                    if (colorRange == 0 && type == "nclx" && colr.size >= 11) {
                        colorRange = if ((colr[10].toInt() and 0x80) != 0) {
                            MediaFormat.COLOR_RANGE_FULL
                        } else {
                            MediaFormat.COLOR_RANGE_LIMITED
                        }
                    }
                }
            }
        }

        val af = audioFormat
        return VideoTech(
            mime = mime,
            codecName = codecName,
            width = width,
            height = height,
            rotation = rotation,
            durationUs = durationUs,
            bitrate = bitrate,
            bitDepth = bitDepth,
            profile = profile,
            level = level,
            colorStandard = colorStandard,
            colorTransfer = colorTransfer,
            colorRange = colorRange,
            frameRate = frameRate,
            hasHdrStatic = hasHdrStatic,
            audioMime = af?.getString(MediaFormat.KEY_MIME),
            audioBitrate = af?.intOr(MediaFormat.KEY_BIT_RATE, 0) ?: 0,
            audioSampleRate = af?.intOr(MediaFormat.KEY_SAMPLE_RATE, 0) ?: 0,
            audioChannels = af?.intOr(MediaFormat.KEY_CHANNEL_COUNT, 0) ?: 0,
        )
    }

    /** Rotation from MediaStore/MMR, for files whose extractor format omits it. */
    fun rotationViaRetriever(path: String): Int {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { mmr.release() }
        }
    }

    fun hevcBitDepth(csd: ByteArray): Int? {
        if (csd.size < 23) return null
        if (csd[0].toInt() and 0xFF != 1) return null
        val lumaMinus8 = csd[17].toInt() and 0x07
        return 8 + lumaMinus8
    }

    fun isTenBitProfile(mime: String, profile: Int): Boolean = when (mime) {
        MediaFormat.MIMETYPE_VIDEO_HEVC ->
            profile == 2 || profile == 0x1000 || profile == 0x2000
        MediaFormat.MIMETYPE_VIDEO_AVC ->
            profile == 110 || profile == 122 || profile == 244
        else -> false
    }

    private fun u16(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun MediaFormat.intOr(key: String, def: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(def) else def

    private fun MediaFormat.longOr(key: String, def: Long): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(def) else def

    private fun MediaFormat.floatOr(key: String, def: Float): Float =
        if (containsKey(key)) runCatching { getFloat(key) }.getOrDefault(def) else def

    private fun MediaFormat.byteBuffer(key: String): ByteArray? {
        if (!containsKey(key)) return null
        val buf = runCatching { getByteBuffer(key) }.getOrNull() ?: return null
        val dup = buf.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }
}
