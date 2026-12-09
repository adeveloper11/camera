package com.abhinav.mediacompressor

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.abhinav.mediacompressor.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val vm: MainViewModel by viewModels()
    private val adapter = ItemAdapter()

    // System Photo Picker – multi-select, no permissions needed
    private val pickMedia = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia() // system max (usually 100)
    ) { uris -> if (uris.isNotEmpty()) vm.add(uris) }

    // File browser (Downloads, WhatsApp, Drive, SD card ...) – multi-select
    private val pickFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) vm.add(uris) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        setupSettings()

        b.btnGallery.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        b.btnCamera.setOnClickListener { startActivity(Intent(this, CameraActivity::class.java)) }
        b.btnFiles.setOnClickListener { pickFiles.launch(arrayOf("image/*", "video/*")) }
        b.btnStart.setOnClickListener {
            if (vm.running.value) vm.cancel() else vm.start()
        }
        b.btnClear.setOnClickListener { vm.clear() }

        if (savedInstanceState == null) handleShareIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.items.combine(vm.running) { items, running -> items to running }
                    .collect { (items, running) -> render(items, running) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        intent ?: return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
                    ?: emptyList()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) vm.add(uris)
    }

    private fun setupSettings() {
        val qualities = VideoCompressor.Quality.entries
        b.spQuality.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qualities.map { it.label })
        b.spQuality.setSelection(qualities.indexOf(vm.videoSettings.quality))

        val res = VideoCompressor.MaxResolution.entries
        b.spResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, res.map { it.label })
        b.spResolution.setSelection(res.indexOf(vm.videoSettings.maxResolution))

        val hevc = VideoCompressor.hevcEncoderAvailable
        b.swHevc.isEnabled = hevc
        b.swHevc.isChecked = hevc && vm.videoSettings.preferHevc
        b.swHevc.text = if (hevc) getString(R.string.use_hevc) else getString(R.string.hevc_unavailable)

        val listener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = syncSettings()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        b.spQuality.onItemSelectedListener = listener
        b.spResolution.onItemSelectedListener = listener
        b.swHevc.setOnCheckedChangeListener { _, _ -> syncSettings() }
    }

    private fun syncSettings() {
        vm.videoSettings = VideoCompressor.Settings(
            quality = VideoCompressor.Quality.entries[b.spQuality.selectedItemPosition],
            maxResolution = VideoCompressor.MaxResolution.entries[b.spResolution.selectedItemPosition],
            preferHevc = b.swHevc.isChecked,
        )
    }

    private fun render(items: List<Item>, running: Boolean) {
        adapter.submit(items)
        b.empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE

        val queued = items.count { it.status == Status.QUEUED }
        b.btnStart.isEnabled = running || queued > 0
        b.btnStart.text = if (running) getString(R.string.cancel) else getString(R.string.compress_n, queued)
        b.btnClear.isEnabled = !running && items.isNotEmpty()
        b.btnGallery.isEnabled = !running
        b.btnFiles.isEnabled = !running
        b.spQuality.isEnabled = !running
        b.spResolution.isEnabled = !running
        b.swHevc.isEnabled = !running && VideoCompressor.hevcEncoderAvailable

        // ColorOS kills/throttles apps once the screen sleeps – keep it awake while working.
        if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val done = items.filter { it.status == Status.DONE }
        val before = done.sumOf { it.originalSize.coerceAtLeast(0) }
        val after = done.sumOf { it.outputSize }
        b.summary.text = when {
            done.isEmpty() -> getString(R.string.summary_hint, MediaStoreSaver.FOLDER)
            else -> getString(
                R.string.summary_done, done.size,
                Formatter.formatShortFileSize(this, before),
                Formatter.formatShortFileSize(this, after),
                if (before > 0) ((1 - after.toDouble() / before) * 100).toInt() else 0,
                MediaStoreSaver.FOLDER,
            )
        }
    }
}
