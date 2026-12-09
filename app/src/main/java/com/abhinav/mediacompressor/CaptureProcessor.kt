package com.abhinav.mediacompressor

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.text.format.Formatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs after every capture, one job at a time, in an app-wide scope so the camera stays
 * usable (and work continues) while a photo is converted or a video is re-encoded.
 * Captures are saved to DCIM/MediaCompressor.
 */
object CaptureProcessor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private val pending = AtomicInteger()
    private val dir = "${Environment.DIRECTORY_DCIM}/${MediaStoreSaver.FOLDER}"

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    private val _lastSaved = MutableStateFlow<Pair<Uri, String>?>(null) // uri, mime
    val lastSaved: StateFlow<Pair<Uri, String>?> = _lastSaved

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private fun size(ctx: Context, v: Long) = Formatter.formatShortFileSize(ctx, v)

    fun photo(context: Context, jpeg: File, toWebp: Boolean, keepOriginal: Boolean) {
        val ctx = context.applicationContext
        val name = "IMG_${stamp()}"
        pending.incrementAndGet()
        scope.launch {
            lock.withLock {
                _status.value = "Saving photo…" + queueSuffix()
                var jpegSaved = false
                try {
                    if (!toWebp || keepOriginal) {
                        val uri = io { MediaStoreSaver.save(ctx, jpeg, "$name.jpg", "image/jpeg", false, dir) }
                        jpegSaved = true
                        _lastSaved.value = uri to "image/jpeg"
                    }
                    if (toWebp) {
                        val webp = File(ctx.cacheDir, "$name.webp")
                        try {
                            io {
                                ImageCompressor.convertToWebp(ctx, Uri.fromFile(jpeg), webp)
                                val uri = MediaStoreSaver.save(ctx, webp, "$name.webp", "image/webp", false, dir)
                                _lastSaved.value = uri to "image/webp"
                            }
                            _status.value = "Photo: ${size(ctx, jpeg.length())} JPEG → ${size(ctx, webp.length())} WebP"
                        } finally {
                            webp.delete()
                        }
                    } else {
                        _status.value = "Photo saved (${size(ctx, jpeg.length())})"
                    }
                } catch (e: Throwable) {
                    // Never lose a shot: fall back to the JPEG
                    if (!jpegSaved) runCatching {
                        val uri = io { MediaStoreSaver.save(ctx, jpeg, "$name.jpg", "image/jpeg", false, dir) }
                        _lastSaved.value = uri to "image/jpeg"
                    }
                    _status.value = "WebP failed, kept JPEG: ${e.message}"
                } finally {
                    jpeg.delete()
                    pending.decrementAndGet()
                }
            }
        }
    }

    fun video(context: Context, mp4: File, compress: Boolean, keepOriginal: Boolean) {
        val ctx = context.applicationContext
        val name = "VID_${stamp()}"
        pending.incrementAndGet()
        scope.launch {
            lock.withLock {
                var originalSaved = false
                suspend fun saveOriginal() {
                    if (originalSaved) return
                    val uri = io { MediaStoreSaver.save(ctx, mp4, "$name.mp4", "video/mp4", true, dir) }
                    originalSaved = true
                    _lastSaved.value = uri to "video/mp4"
                }
                try {
                    if (!compress || keepOriginal) {
                        _status.value = "Saving video…" + queueSuffix()
                        saveOriginal()
                    }
                    if (!compress) {
                        _status.value = "Video saved (${size(ctx, mp4.length())})"
                        return@withLock
                    }
                    val out = File(ctx.cacheDir, "${name}_compressed.mp4")
                    try {
                        // Camera footage: keep full resolution, high quality, HEVC
                        val settings = VideoCompressor.Settings(
                            quality = VideoCompressor.Quality.HIGH,
                            maxResolution = VideoCompressor.MaxResolution.ORIGINAL,
                            preferHevc = true,
                        )
                        val desc = VideoCompressor.compress(ctx, Uri.fromFile(mp4), out, settings) { p ->
                            _status.value = "Compressing video $p%" + queueSuffix()
                        }
                        if (out.length() in 1 until mp4.length()) {
                            val uri = io {
                                MediaStoreSaver.save(ctx, out, "${name}_compressed.mp4", "video/mp4", true, dir)
                            }
                            _lastSaved.value = uri to "video/mp4"
                            _status.value = "Video: ${size(ctx, mp4.length())} → ${size(ctx, out.length())} ($desc)"
                        } else {
                            saveOriginal()
                            _status.value = "Original was already smaller – kept it"
                        }
                    } finally {
                        out.delete()
                    }
                } catch (e: Throwable) {
                    runCatching { saveOriginal() }
                    _status.value = "Compression failed, kept original: ${e.message}"
                } finally {
                    mp4.delete()
                    pending.decrementAndGet()
                }
            }
        }
    }

    private fun queueSuffix(): String {
        val n = pending.get() - 1
        return if (n > 0) "  (+$n waiting)" else ""
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
