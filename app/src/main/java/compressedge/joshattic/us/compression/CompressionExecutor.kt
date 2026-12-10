package compressedge.joshattic.us.compression

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.DefaultMuxer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import compressedge.joshattic.us.R
import compressedge.joshattic.us.policy.BitrateMode
import compressedge.joshattic.us.utils.VolumeAudioProcessor
import java.io.File
import kotlin.math.abs
import android.os.Handler
import android.os.Looper
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs a single Media3 Transformer export for either the foreground or background path. */
@OptIn(UnstableApi::class)
object CompressionExecutor {

    data class Params(
        val inputUri: Uri,
        val outputPath: String,
        val videoMimeType: String,
        val outputHeight: Int,
        val outputFps: Int,
        val originalWidth: Int,
        val originalHeight: Int,
        val originalFps: Float,
        val targetBitrate: Int,
        val audioBitrate: Int,
        val audioCodec: String,
        val removeAudio: Boolean,
        val audioVolume: Float,
        val bitrateMode: BitrateMode = BitrateMode.CAP,
        val inPlace: Boolean = false,
        val isHdr: Boolean = false,
        val bitDepth: Int = 8,
        val forceSdr: Boolean = false,
        val rotation: Int = 0,
        val durationMs: Long = 0L,
        val sourcePath: String? = null,
        val sourceTech: compressedge.joshattic.us.media.VideoTech? = null,
        val expectedWidth: Int = 0,
        val expectedHeight: Int = 0,
        val expectedRotation: Int = -1,
        val expectedTenBit: Boolean = false,
        val expectedHdr: Boolean = false,
        val onHdrToneMap: (() -> Unit)? = null,
    )

    fun execute(
        context: Context,
        params: Params,
        onCompleted: (Long, ExportResult) -> Unit,
        onError: (ExportException) -> Unit
    ): Transformer {
        val videoMimeType = params.videoMimeType

        val decoderFactory = DefaultDecoderFactory.Builder(context)
            .setEnableDecoderFallback(true)
            .build()

        // Keep the original AAC track bit-exact when nothing asks for an audio change.
        val passAudioThrough = !params.removeAudio &&
            abs(params.audioVolume - 1f) < 0.001f &&
            params.audioCodec == MimeTypes.AUDIO_AAC &&
            params.sourceTech?.audioMime == MimeTypes.AUDIO_AAC
        val audioEncoderSettings = if (passAudioThrough) {
            AudioEncoderSettings.DEFAULT
        } else {
            AudioEncoderSettings.Builder()
                .setBitrate(params.audioBitrate)
                .build()
        }

        val cbrEncoderFactory = DefaultEncoderFactory.Builder(context)
            .setEnableFallback(true)
            .setRequestedVideoEncoderSettings(
                videoEncoderSettings(params, android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            )
            .setRequestedAudioEncoderSettings(audioEncoderSettings)
            .build()

        val vbrEncoderFactory = DefaultEncoderFactory.Builder(context)
            .setEnableFallback(true)
            .setRequestedVideoEncoderSettings(
                videoEncoderSettings(params, android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            )
            .setRequestedAudioEncoderSettings(audioEncoderSettings)
            .build()

        // Offline transcoding: VBR gives better quality per byte. The quality mode always
        // uses VBR; the other modes keep the previous per-vendor choice.
        val preferVbr = params.bitrateMode == BitrateMode.QUALITY || isMediaTekDeviceOrEncoder(videoMimeType)
        val primaryEncoderFactory = if (preferVbr) vbrEncoderFactory else cbrEncoderFactory
        val fallbackEncoderFactory = if (preferVbr) cbrEncoderFactory else vbrEncoderFactory

        val encoderFactory = object : Codec.EncoderFactory {
            override fun createForAudioEncoding(
                format: androidx.media3.common.Format,
                logSessionId: android.media.metrics.LogSessionId?
            ): Codec {
                return primaryEncoderFactory.createForAudioEncoding(format, logSessionId)
            }

            override fun createForVideoEncoding(
                format: androidx.media3.common.Format,
                logSessionId: android.media.metrics.LogSessionId?
            ): Codec {
                val targetFps = if (params.outputFps > 0) params.outputFps.toFloat() else params.originalFps
                var modifiedFormatBuilder = format.buildUpon()
                if (targetFps > 0f) {
                    modifiedFormatBuilder.setFrameRate(targetFps)
                }
                if (format.colorInfo == null || !androidx.media3.common.ColorInfo.isTransferHdr(format.colorInfo)) {
                    modifiedFormatBuilder.setColorInfo(sdrColorInfo(params, format.colorInfo))
                }
                val modifiedFormat = modifiedFormatBuilder.build()

                return try {
                    primaryEncoderFactory.createForVideoEncoding(modifiedFormat, logSessionId)
                } catch (e: Exception) {
                    fallbackEncoderFactory.createForVideoEncoding(modifiedFormat, logSessionId)
                }
            }

            override fun audioNeedsEncoding(): Boolean = primaryEncoderFactory.audioNeedsEncoding()
            override fun videoNeedsEncoding(): Boolean = primaryEncoderFactory.videoNeedsEncoding()
        }

        val audioMimeType = when (params.audioCodec) {
            MimeTypes.AUDIO_OPUS -> MimeTypes.AUDIO_OPUS
            else -> MimeTypes.AUDIO_AAC
        }

        val transformerBuilder = Transformer.Builder(context)
            .setLooper(Looper.getMainLooper())
            .setVideoMimeType(videoMimeType)
            .setAudioMimeType(audioMimeType)
            .apply {
                if (audioMimeType == MimeTypes.AUDIO_OPUS) {
                    // The in-app MP4 muxer does not support Opus on all Media3 versions.
                    setMuxerFactory(DefaultMuxer.Factory())
                } else {
                    // Disable "streamable output": it reserves room for a leading moov, while
                    // Mp4TimePatcher needs moov to be the LAST box so that metadata can be
                    // rewritten without touching sample offsets.
                    setMuxerFactory(InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(false))
                }
                if (params.inPlace) {
                    // Burn the display orientation into the pixels: portrait frames, rotation 0.
                    setPortraitEncodingEnabled(true)
                }
            }
            .setAssetLoaderFactory(DefaultAssetLoaderFactory(context, decoderFactory, Clock.DEFAULT, android.media.metrics.LogSessionId.LOG_SESSION_ID_NONE))
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    onCompleted(File(params.outputPath).length(), exportResult)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    onError(exportException)
                }
            })

        val transformer = transformerBuilder.build()

        val effectsList = mutableListOf<Effect>()
        val skipVideoEffects = params.inPlace || params.isHdr

        if (!skipVideoEffects) {
            if (params.outputHeight > 0 && params.outputHeight != params.originalHeight) {
                val aspectRatio =
                    if (params.originalHeight > 0) params.originalWidth.toFloat() / params.originalHeight else 16f / 9f
                var width = (params.outputHeight * aspectRatio).toInt()
                var height = params.outputHeight

                if (width % 2 != 0) width -= 1
                if (height % 2 != 0) height -= 1

                if (width > 0 && height > 0) {
                    effectsList.add(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT))
                }
            }

            if (params.outputFps > 0 && params.outputFps.toFloat() < params.originalFps) {
                effectsList.add(FrameDropEffect.createSimpleFrameDropEffect(params.originalFps, params.outputFps.toFloat()))
            }
        }

        val mediaItem = MediaItem.fromUri(params.inputUri)
        val audioProcessors: List<AudioProcessor> = when {
            params.removeAudio -> emptyList()
            abs(params.audioVolume - 1f) > 0.001f -> listOf(
                VolumeAudioProcessor().apply { setVolume(params.audioVolume) }
            )
            else -> emptyList()
        }
        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
            .setEffects(Effects(audioProcessors, effectsList))
            .setRemoveAudio(params.removeAudio)
            .build()

        val toneMapToSdr = params.isHdr && params.forceSdr
        val hdrMode = if (toneMapToSdr) {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        } else {
            Composition.HDR_MODE_KEEP_HDR
        }
        if (toneMapToSdr) params.onHdrToneMap?.invoke()

        val composition = Composition.Builder(
            listOf(EditedMediaItemSequence.withAudioAndVideoFrom(listOf(editedMediaItem)))
        )
            .setHdrMode(hdrMode)
            .build()

        transformer.start(composition, params.outputPath)
        return transformer
    }

    /**
     * Explicit SDR [ColorInfo] so the encoder receives primaries / transfer /
     * range instead of falling back to vendor defaults. When the source is HDR
     * and the user opted into tone-mapping, the result is BT.709 limited SDR.
     * Otherwise the source primaries/range are kept; only the transfer is
     * forced to SDR.
     */
    private fun sdrColorInfo(params: Params, source: ColorInfo?): ColorInfo {
        if (params.forceSdr) return ColorInfo.SDR_BT709_LIMITED
        val tech = params.sourceTech
        val space = when {
            source != null && source.colorSpace >= 0 -> source.colorSpace
            tech?.colorStandard == MediaFormat.COLOR_STANDARD_BT2020 -> C.COLOR_SPACE_BT2020
            tech?.colorStandard == MediaFormat.COLOR_STANDARD_BT601_NTSC ||
                tech?.colorStandard == MediaFormat.COLOR_STANDARD_BT601_PAL -> C.COLOR_SPACE_BT601
            else -> C.COLOR_SPACE_BT709
        }
        val range = when {
            source != null && source.colorRange >= 0 -> source.colorRange
            tech?.colorRange == MediaFormat.COLOR_RANGE_FULL -> C.COLOR_RANGE_FULL
            else -> C.COLOR_RANGE_LIMITED
        }
        return ColorInfo.Builder()
            .setColorSpace(space)
            .setColorRange(range)
            .setColorTransfer(C.COLOR_TRANSFER_SDR)
            .build()
    }

    private fun videoEncoderSettings(params: Params, bitrateMode: Int): VideoEncoderSettings {
        val builder = VideoEncoderSettings.Builder()
            .setBitrate(params.targetBitrate)
            .setBitrateMode(bitrateMode)
        // B-frames improve quality per byte for offline encodes. Only enabled for the
        // quality mode; it is the least risky place to try it.
        if (params.bitrateMode == BitrateMode.QUALITY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMaxBFrames(2) }
        }
        return builder.build()
    }

    suspend fun executeSuspend(
        context: Context,
        params: Params,
        onProgress: (androidx.media3.transformer.ProgressHolder, Transformer) -> Unit
    ): ExportResult = withContext(Dispatchers.Main) {
        var progressJob: Job? = null
        try {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                val transformer = try {
                    execute(
                        context,
                        params,
                        onCompleted = { _, exportResult -> if (cont.isActive) cont.resume(exportResult) },
                        onError = { err -> if (cont.isActive) cont.resumeWithException(err) }
                    )
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return@suspendCancellableCoroutine
                }

                progressJob = launch {
                    while (isActive) {
                        val holder = androidx.media3.transformer.ProgressHolder()
                        val state = transformer.getProgress(holder)
                        if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                            onProgress(holder, transformer)
                        }
                        delay(200)
                    }
                }

                cont.invokeOnCancellation {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        try {
                            transformer.cancel()
                        } catch (_: Exception) {}
                    } else {
                        Handler(Looper.getMainLooper()).post {
                            try {
                                transformer.cancel()
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
        } finally {
            progressJob?.cancel()
        }
    }

    fun errorMessage(context: Context, exception: ExportException): String {
        val isCodecError = exception.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED ||
            exception.errorCode == ExportException.ERROR_CODE_ENCODER_INIT_FAILED
        val isDecoderInitError = exception.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED
        val isEncoderInitError = exception.errorCode == ExportException.ERROR_CODE_ENCODER_INIT_FAILED
        val isMuxerError = exception.errorCode == ExportException.ERROR_CODE_MUXING_FAILED
        val isHuawei = Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true)

        val isDecodeFailure = exception.errorCode == ExportException.ERROR_CODE_DECODING_FAILED ||
            exception.errorCode == ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        val isEncodeFailure = exception.errorCode == ExportException.ERROR_CODE_ENCODING_FAILED ||
            exception.errorCode == ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED
        val isCodecRuntimeFailure = exception.cause is android.media.MediaCodec.CodecException

        return when {
            isMuxerError && isHuawei -> context.getString(R.string.error_huawei_muxer)
            isDecoderInitError || isDecodeFailure -> context.getString(R.string.error_decoder_config_unsupported)
            isEncoderInitError || isEncodeFailure -> context.getString(R.string.error_encoder_config_unsupported)
            isCodecError || isCodecRuntimeFailure -> context.getString(R.string.error_codec_unsupported)
            else -> (exception.localizedMessage ?: context.getString(R.string.error_unknown))
                .lineSequence()
                .firstOrNull()
                ?.take(300)
                ?: context.getString(R.string.error_unknown)
        }
    }

    private fun isMediaTekDeviceOrEncoder(mimeType: String): Boolean {
        try {
            val hardware = Build.HARDWARE.lowercase()
            val board = Build.BOARD.lowercase()
            val manufacturer = Build.MANUFACTURER.lowercase()
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.lowercase() else ""

            if (hardware.contains("mediatek") || board.contains("mediatek") || manufacturer.contains("mediatek") ||
                soc.contains("mediatek") || soc.contains("dimensity") ||
                hardware.matches(Regex(""".*mt\d{4}.*""")) || board.matches(Regex(""".*mt\d{4}.*"""))
            ) {
                return true
            }

            val list = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) {
                    val name = info.name.lowercase()
                    if (name.contains("mtk") || name.contains("mediatek")) {
                        return true
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }
}
