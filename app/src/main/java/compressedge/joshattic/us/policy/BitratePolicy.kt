package compressedge.joshattic.us.policy

import compressedge.joshattic.us.media.VideoTech
import kotlin.math.max
import kotlin.math.roundToLong

enum class BitrateMode { CAP, RATIO, QUALITY, TARGET_SIZE }

enum class QualityTier { LOW, MEDIUM, HIGH }

enum class Decision { COMPRESS, SKIP, UNSUPPORTED }

data class PolicyConfig(
    val mode: BitrateMode = BitrateMode.CAP,
    /** Only used by [BitrateMode.RATIO]. */
    val ratioPercent: Int = 60,
    /** Only used by [BitrateMode.QUALITY]. */
    val qualityTier: QualityTier = QualityTier.MEDIUM,
    val hdrBoost: Boolean = true,
    /** Explicit opt-in: tone-map 10-bit HDR to 8-bit BT.709 when no 10-bit encoder exists. */
    val forceSdr: Boolean = false,
    /** Only used by [BitrateMode.TARGET_SIZE]. */
    val targetBps: Int = 0,
) {
    fun normalized(): PolicyConfig = copy(
        ratioPercent = ratioPercent.coerceIn(5, 100),
    )
}

data class Verdict(
    val decision: Decision,
    val reason: String,
    val targetBps: Int,
    val estimatedBytes: Long,
    val targetBitDepth: Int,
    val toneMapHdr: Boolean,
    val keepHdrMetadata: Boolean,
)

/**
 * Bitrate policy for in-place replacement.
 *
 * - CAP: resolution budget (4K+ 22M, 1440p 14M, 1080p 8M, 720p 4.5M, below 2.5M) with HDR x1.2.
 *   A file at or under cap x1.3 is skipped, which makes a second run a no-op.
 * - QUALITY: bits-per-pixel budget, i.e. a predictable "constant quality" replacement.
 * - RATIO: percentage of the source bitrate.
 * - TARGET_SIZE: caller supplies a bitrate derived from the absolute target size.
 */
object BitratePolicy {

    const val SKIP_FACTOR = 1.3
    private const val MIN_TARGET_BPS = 300_000

    fun capBps(width: Int, height: Int): Int {
        val longSide = max(width, height)
        return when {
            longSide >= 3800 -> 22_000_000
            longSide >= 2500 -> 14_000_000
            longSide >= 1900 -> 8_000_000
            longSide >= 1200 -> 4_500_000
            else -> 2_500_000
        }
    }

    fun capLabel(width: Int, height: Int): String = when {
        max(width, height) >= 3800 -> "4K+"
        max(width, height) >= 2500 -> "1440p"
        max(width, height) >= 1900 -> "1080p"
        max(width, height) >= 1200 -> "720p"
        else -> "<720p"
    }

    fun bpp(isHevc: Boolean, tier: QualityTier): Double = when (tier) {
        QualityTier.LOW -> if (isHevc) 0.05 else 0.08
        QualityTier.MEDIUM -> if (isHevc) 0.08 else 0.12
        QualityTier.HIGH -> if (isHevc) 0.12 else 0.18
    }

    fun qualityBps(tech: VideoTech, tier: QualityTier): Int {
        val fps = if (tech.frameRate > 0f) tech.frameRate.coerceIn(24f, 60f) else 30f
        return qualityBps(tech.displayWidth, tech.displayHeight, fps, tech.isHevc, tier)
    }

    fun qualityBps(width: Int, height: Int, fps: Float, isHevc: Boolean, tier: QualityTier): Int {
        if (width <= 0 || height <= 0) return 0
        val safeFps = if (fps > 0f) fps.coerceIn(24f, 60f) else 30f
        val raw = bpp(isHevc, tier) * width * height * safeFps
        return raw.toInt()
    }

    fun classify(
        tech: VideoTech,
        sourceBitrateBps: Int,
        sizeBytes: Long,
        config: PolicyConfig,
        tenBitEncoderAvailable: Boolean,
        audioPassthrough: Boolean,
        audioTargetBps: Int,
        outputIsHevc: Boolean = tech.isHevc,
    ): Verdict {
        val cfg = config.normalized()
        val tenBit = tech.isTenBit
        var toneMap = false
        var targetBitDepth = if (tenBit) 10 else 8
        var keepHdr = tech.isHdr

        if (tenBit && !tenBitEncoderAvailable) {
            if (!cfg.forceSdr) {
                return Verdict(
                    Decision.UNSUPPORTED,
                    "10-bit source, but this device has no 10-bit HEVC hardware encoder (enable force SDR to override)",
                    0, sizeBytes, 10, false, false,
                )
            }
            toneMap = true
            targetBitDepth = 8
            keepHdr = false
        }

        if (!tech.isHevc && !tech.isAvc) {
            return Verdict(
                Decision.UNSUPPORTED,
                "Codec ${tech.mime.substringAfterLast('/')} is not supported (HEVC / H.264 only)",
                0, sizeBytes, targetBitDepth, false, false,
            )
        }
        if (sizeBytes <= 0 || tech.durationUs <= 0) {
            return Verdict(Decision.SKIP, "Cannot read duration/size", 0, sizeBytes, targetBitDepth, false, false)
        }

        val effectiveBps = if (sourceBitrateBps > 0) sourceBitrateBps
        else (sizeBytes * 8.0 / (tech.durationUs / 1_000_000.0)).toInt()
        if (effectiveBps <= 0) {
            return Verdict(Decision.SKIP, "Unknown bitrate", 0, sizeBytes, targetBitDepth, false, false)
        }

        val capRaw = capBps(tech.displayWidth, tech.displayHeight)
        val cap = if (cfg.hdrBoost && tech.isHdr) (capRaw * 1.2).toInt() else capRaw

        if (cfg.mode == BitrateMode.CAP && effectiveBps <= (cap * SKIP_FACTOR)) {
            return Verdict(
                Decision.SKIP,
                "Already efficient: ${mbps(effectiveBps)} <= ${mbps((cap * SKIP_FACTOR).toLong())} " +
                    "(${capLabel(tech.displayWidth, tech.displayHeight)} cap x1.3)",
                0, sizeBytes, targetBitDepth, false, keepHdr,
            )
        }

        var target: Int
        var reason: String
        when (cfg.mode) {
            BitrateMode.CAP -> {
                target = cap
                reason = "Resolution cap ${mbps(cap)}"
                if (cfg.hdrBoost && tech.isHdr) reason += " (HDR x1.2)"
            }

            BitrateMode.QUALITY -> {
                val qFps = if (tech.frameRate > 0f) tech.frameRate.coerceIn(24f, 60f) else 30f
                target = qualityBps(tech.displayWidth, tech.displayHeight, qFps, outputIsHevc, cfg.qualityTier)
                if (cfg.hdrBoost && tech.isHdr) target = (target * 1.2).toInt()
                reason = "Quality ${cfg.qualityTier.name.lowercase()} " +
                    "(${String.format(java.util.Locale.US, "%.3f", bpp(outputIsHevc, cfg.qualityTier))} bpp -> ${mbps(target)})"
                if (cfg.hdrBoost && tech.isHdr) reason += " (HDR x1.2)"
                if (effectiveBps <= target * SKIP_FACTOR) {
                    return Verdict(
                        Decision.SKIP,
                        "Source ${mbps(effectiveBps)} is already within 1.3x of the quality target ${mbps(target)}",
                        0, sizeBytes, targetBitDepth, false, keepHdr,
                    )
                }
            }

            BitrateMode.RATIO -> {
                target = (effectiveBps * cfg.ratioPercent / 100.0).toInt()
                reason = "Ratio ${cfg.ratioPercent}%"
                if (cfg.hdrBoost && tech.isHdr) {
                    target = (target * 1.2).toInt()
                    reason += " (HDR x1.2)"
                }
                if (target >= effectiveBps * 0.95) {
                    return Verdict(
                        Decision.SKIP,
                        "Ratio target ${mbps(target)} gives no gain over source ${mbps(effectiveBps)}",
                        0, sizeBytes, targetBitDepth, false, keepHdr,
                    )
                }
            }

            BitrateMode.TARGET_SIZE -> {
                target = cfg.targetBps
                reason = "Target size (${mbps(target)})"
                if (target <= 0) {
                    return Verdict(Decision.SKIP, "Invalid target size", 0, sizeBytes, targetBitDepth, false, keepHdr)
                }
                if (target >= effectiveBps * 0.95) {
                    return Verdict(
                        Decision.SKIP,
                        "Target ${mbps(target)} is not below source ${mbps(effectiveBps)}",
                        0, sizeBytes, targetBitDepth, false, keepHdr,
                    )
                }
            }
        }

        if (target < MIN_TARGET_BPS) target = MIN_TARGET_BPS
        if (target >= effectiveBps * 0.99) {
            return Verdict(Decision.SKIP, "Target bitrate is not below the source", 0, sizeBytes, targetBitDepth, false, keepHdr)
        }

        val audioBps = if (audioPassthrough) max(0, tech.audioBitrate) else max(0, audioTargetBps)
        val seconds = tech.durationUs / 1_000_000.0
        val estimated = ((target + audioBps) * seconds / 8.0).roundToLong()
        if (toneMap) reason += "; forced SDR tone-map (8-bit BT.709)"
        return Verdict(Decision.COMPRESS, reason, target, estimated, targetBitDepth, toneMap, keepHdr)
    }

    fun mbps(bps: Long): String {
        val v = bps / 1_000_000.0
        return String.format(java.util.Locale.US, "%.1fMbps", v)
    }

    fun mbps(bps: Int): String = mbps(bps.toLong())

    /**
     * Target bitrate for the UI estimate, or null when the same settings would
     * skip the file. Mirrors the target computation in [classify]; keep the two
     * in sync when changing a mode.
     */
    fun estimateTargetBps(
        mode: BitrateMode,
        width: Int,
        height: Int,
        fps: Float,
        outputIsHevc: Boolean,
        isHdr: Boolean,
        sourceBps: Int,
        ratioPercent: Int = 70,
        qualityTier: QualityTier = QualityTier.MEDIUM,
        targetSizeBps: Int = 0,
    ): Int? {
        if (width <= 0 || height <= 0 || sourceBps <= 0) return null
        val boost = if (isHdr) 1.2 else 1.0
        val target = when (mode) {
            BitrateMode.CAP -> {
                val cap = (capBps(width, height) * boost).toInt()
                if (sourceBps <= cap * SKIP_FACTOR) null else cap
            }
            BitrateMode.QUALITY -> {
                val q = (qualityBps(width, height, fps, outputIsHevc, qualityTier) * boost).toInt()
                if (sourceBps <= q * SKIP_FACTOR) null else q
            }
            BitrateMode.RATIO -> {
                val t = (sourceBps * ratioPercent / 100.0 * boost).toInt()
                if (t >= sourceBps * 0.95) null else t
            }
            BitrateMode.TARGET_SIZE -> {
                if (targetSizeBps <= 0 || targetSizeBps >= sourceBps * 0.95) null else targetSizeBps
            }
        } ?: return null
        return target.coerceAtLeast(MIN_TARGET_BPS)
    }
}
