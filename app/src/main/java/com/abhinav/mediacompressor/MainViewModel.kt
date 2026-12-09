package com.abhinav.mediacompressor

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

enum class Status { QUEUED, WORKING, DONE, SKIPPED, FAILED }

data class Item(
    val id: Long,
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val originalSize: Long,
    val status: Status = Status.QUEUED,
    val progress: Int = 0,
    val outputSize: Long = 0,
    val message: String = "",
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val ids = AtomicLong()
    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    var videoSettings = VideoCompressor.Settings()
    private var job: Job? = null

    fun add(uris: List<Uri>) {
        val ctx = getApplication<Application>()
        val known = _items.value.map { it.uri }.toSet()
        val added = uris.distinct().filterNot { it in known }.mapNotNull { uri ->
            val meta = MediaStoreSaver.query(ctx, uri)
            val mime = meta.mime ?: ""
            val isVideo = mime.startsWith("video/")
            if (!isVideo && !mime.startsWith("image/")) return@mapNotNull null
            Item(ids.incrementAndGet(), uri, meta.name, isVideo, meta.size)
        }
        _items.update { it + added }
    }

    fun clear() {
        if (_running.value) return
        _items.value = emptyList()
    }

    fun cancel() {
        job?.cancel()
    }

    fun start() {
        if (_running.value) return
        job = viewModelScope.launch {
            _running.value = true
            try {
                while (true) {
                    val next = _items.value.firstOrNull { it.status == Status.QUEUED } ?: break
                    process(next)
                }
            } finally {
                // Anything left mid-way when cancelled goes back to the queue
                _items.update { list ->
                    list.map { if (it.status == Status.WORKING) it.copy(status = Status.QUEUED, progress = 0, message = "Cancelled") else it }
                }
                _running.value = false
            }
        }
    }

    private fun set(id: Long, f: (Item) -> Item) =
        _items.update { list -> list.map { if (it.id == id) f(it) else it } }

    private suspend fun process(item: Item) {
        val ctx = getApplication<Application>()
        set(item.id) { it.copy(status = Status.WORKING, progress = 0, message = "") }
        val base = item.name.substringBeforeLast('.', item.name)
        val tmp = File(ctx.cacheDir, "out_${item.id}" + if (item.isVideo) ".mp4" else ".webp")
        try {
            if (item.isVideo) {
                val desc = VideoCompressor.compress(ctx, item.uri, tmp, videoSettings) { p ->
                    set(item.id) { it.copy(progress = p) }
                }
                val outSize = tmp.length()
                if (item.originalSize in 1..outSize) {
                    // Re-encoding made it bigger: the original is already well compressed.
                    set(item.id) {
                        it.copy(status = Status.SKIPPED, progress = 100, outputSize = outSize,
                            message = "Already optimal – compressed copy was not smaller")
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        MediaStoreSaver.save(ctx, tmp, "${base}_compressed.mp4", "video/mp4", true)
                    }
                    set(item.id) { it.copy(status = Status.DONE, progress = 100, outputSize = outSize, message = desc) }
                }
            } else {
                withContext(Dispatchers.IO) {
                    ImageCompressor.convertToWebp(ctx, item.uri, tmp)
                    MediaStoreSaver.save(ctx, tmp, "$base.webp", "image/webp", false)
                }
                val outSize = tmp.length()
                val note = if (item.originalSize in 1..outSize) "WebP is not smaller than the original" else "WebP q90"
                set(item.id) { it.copy(status = Status.DONE, progress = 100, outputSize = outSize, message = note) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImageCompressor.TooLargeException) {
            set(item.id) { it.copy(status = Status.SKIPPED, message = e.message ?: "Too large") }
        } catch (e: OutOfMemoryError) {
            set(item.id) { it.copy(status = Status.FAILED, message = "Image too large for this phone's memory") }
        } catch (e: Throwable) {
            set(item.id) { it.copy(status = Status.FAILED, message = e.message ?: e.javaClass.simpleName) }
        } finally {
            tmp.delete()
        }
    }
}
