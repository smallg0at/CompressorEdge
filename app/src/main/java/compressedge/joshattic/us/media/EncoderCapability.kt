package compressedge.joshattic.us.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * Hardware encoder capability probe for 10-bit / HDR HEVC.
 *
 * Mirrors the checks Media3's `EncoderUtil.isHdrEditingSupported` performs, so that the
 * app can decide "keep HDR" vs "unsupported" BEFORE starting a long encode instead of
 * letting Media3 silently fall back to SDR tone mapping.
 */
object EncoderCapability {

    data class Hevc(
        val tenBit: Boolean,
        val hdrEditing: Boolean,
        val hlgEditing: Boolean,
        val encoderNames: List<String>,
    )

    fun hevc(): Hevc {
        var tenBit = false
        var hdrEditing = false
        var hlgEditing = false
        val names = ArrayList<String>()
        if (Build.VERSION.SDK_INT < 29) return Hevc(false, false, false, emptyList())
        runCatching {
            val list = MediaCodecList(MediaCodecList.ALL_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) continue
                if (info.isAlias) continue
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: continue
                val profiles = caps.profileLevels.map { it.profile }.toSet()
                val colors = caps.colorFormats.toSet()
                val profilesTenBit = profiles.any {
                    it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                }
                val colorsTenBit = colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)
                val isTenBit = profilesTenBit || colorsTenBit
                val hdr = isFeature(info, MediaFormat.MIMETYPE_VIDEO_HEVC, "hdr-editing")
                val hlg = Build.VERSION.SDK_INT >= 35 &&
                    isFeature(info, MediaFormat.MIMETYPE_VIDEO_HEVC, "hlg-editing")
                if (isTenBit) tenBit = true
                if (hdr) hdrEditing = true
                if (hlg) hlgEditing = true
                if (isTenBit || hdr || hlg) names.add(info.name)
            }
        }
        return Hevc(tenBit, hdrEditing, hlgEditing, names)
    }

    fun hasTenBitHevc(): Boolean = hevc().tenBit

    fun hasHdrHevc(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val info = hevc()
        return info.tenBit && (info.hdrEditing || info.hlgEditing)
    }

    private fun isFeature(info: MediaCodecInfo, mime: String, feature: String): Boolean =
        runCatching {
            info.getCapabilitiesForType(mime).isFeatureSupported(feature)
        }.getOrDefault(false)
}
