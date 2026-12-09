package com.abhinav.mediacompressor

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Re-encodes video with the phone's hardware encoder via Media3 Transformer.
 *  - H.265/HEVC (≈40-50% smaller than H.264 at equal quality) when the device has an
 *    HEVC encoder, otherwise H.264/AVC. Output is a standard .mp4.
 *  - Bitrate is chosen from resolution x frame-rate (bits-per-pixel), and never above
 *    80% of the source bitrate.
 *  - Optional downscale so the short side is at most 1080 / 720 px.
 *  - HDR clips are tone-mapped to SDR if the HDR encode fails.
 *  - Audio is re-encoded to AAC (passed through when already compatible).
 */
@OptIn(UnstableApi::class)
object VideoCompressor {

    enum class Quality(val label: String, val factor: Float) {
        HIGH("High quality", 1.5f),
        BALANCED("Balanced", 1.0f),
        SMALL("Smallest file", 0.6f),
    }

    enum class MaxResolution(val label: String, val shortSide: Int?) {
        ORIGINAL("Keep resolution", null),
        P1080("Max 1080p", 1080),
        P720("Max 720p", 720),
    }

    data class Settings(
        val quality: Quality = Quality.BALANCED,
        val maxResolution: MaxResolution = MaxResolution.P1080,
        val preferHevc: Boolean = true,
    )

    private data class SourceInfo(
        val width: Int, val height: Int, val rotation: Int,
        val fps: Float, val bitrate: Int?,
    )

    val hevcEncoderAvailable: Boolean by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MimeTypes.VIDEO_H265, true) }
        }
    }

    /**
     * Must be called from the main thread (Transformer needs a Looper).
     * [onProgress] receives 0..100.
     */
    suspend fun compress(
        context: Context,
        source: Uri,
        outFile: File,
        settings: Settings,
        onProgress: (Int) -> Unit,
    ): String {
        val info = withContext(Dispatchers.IO) { readSourceInfo(context, source) }
        val useHevc = settings.preferHevc && hevcEncoderAvailable
        val firstMime = if (useHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264

        return try {
            export(context, source, outFile, info, settings, firstMime, toneMap = false, onProgress)
        } catch (first: ExportException) {
            // Typical causes: HDR clip the encoder can't keep, or a flaky HEVC encoder.
            outFile.delete()
            export(context, source, outFile, info, settings, MimeTypes.VIDEO_H264, toneMap = true, onProgress)
        }
    }

    private suspend fun export(
        context: Context,
        source: Uri,
        outFile: File,
        info: SourceInfo,
        settings: Settings,
        videoMime: String,
        toneMap: Boolean,
        onProgress: (Int) -> Unit,
    ): String = coroutineScope {
        // Displayed size (rotation applied)
        val rotated = info.rotation % 180 != 0
        var w = if (rotated) info.height else info.width
        var h = if (rotated) info.width else info.height

        val videoEffects = mutableListOf<androidx.media3.common.Effect>()
        settings.maxResolution.shortSide?.let { limit ->
            val short = min(w, h)
            if (short > limit) {
                val scale = limit.toFloat() / short
                w = even(w * scale)
                h = even(h * scale)
                videoEffects += Presentation.createForWidthAndHeight(
                    w, h, Presentation.LAYOUT_SCALE_TO_FIT
                )
            }
        }

        val bitrate = targetBitrate(w, h, info, settings.quality, videoMime)

        val encoderFactory = DefaultEncoderFactory.Builder(context.applicationContext)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(bitrate).build()
            )
            .setEnableFallback(true)
            .build()

        val edited = EditedMediaItem.Builder(MediaItem.fromUri(source))
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val compositionBuilder = Composition.Builder(listOf(EditedMediaItemSequence(listOf(edited))))
        if (toneMap) {
            compositionBuilder.setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        }
        val composition = compositionBuilder.build()

        var transformer: Transformer? = null
        val poller = launch {
            val holder = ProgressHolder()
            while (true) {
                delay(300)
                val t = transformer ?: continue
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress)
                }
            }
        }

        try {
            suspendCancellableCoroutine { cont ->
                val t = Transformer.Builder(context.applicationContext)
                    .setVideoMimeType(videoMime)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(describe(videoMime, w, h, bitrate))
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    })
                    .build()
                transformer = t
                cont.invokeOnCancellation { t.cancel() }
                t.start(composition, outFile.absolutePath)
            }
        } finally {
            poller.cancel()
        }
    }

    private fun describe(mime: String, w: Int, h: Int, bitrate: Int): String {
        val codec = if (mime == MimeTypes.VIDEO_H265) "HEVC" else "H.264"
        return "$codec ${w}x$h @ ${"%.1f".format(bitrate / 1_000_000f)} Mbps"
    }

    private fun even(v: Float): Int = max(2, (v / 2f).roundToInt() * 2)

    private fun targetBitrate(w: Int, h: Int, info: SourceInfo, q: Quality, mime: String): Int {
        // bits per pixel per frame; HEVC needs ~40% less than H.264 for the same quality
        val bpp = if (mime == MimeTypes.VIDEO_H265) 0.06f else 0.10f
        val fps = info.fps.coerceIn(15f, 60f)
        var target = (w.toLong() * h * fps * bpp * q.factor).toLong()
        info.bitrate?.let { src -> if (src > 0) target = min(target, (src * 0.8).toLong()) }
        return target.coerceIn(500_000L, 40_000_000L).toInt()
    }

    private fun readSourceInfo(context: Context, uri: Uri): SourceInfo {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            fun int(key: Int) = r.extractMetadata(key)?.toIntOrNull()
            val width = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: 1920
            val height = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: 1080
            val rotation = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0
            val bitrate = int(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            var fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull() ?: 0f
            if (fps <= 0f) {
                val frames = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                fps = if (frames != null && durMs != null && durMs > 0) frames * 1000f / durMs else 30f
            }
            return SourceInfo(width, height, rotation, fps, bitrate)
        } finally {
            r.release()
        }
    }
}
