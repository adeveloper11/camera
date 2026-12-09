package com.abhinav.mediacompressor

import android.content.Context
import androidx.camera.core.ImageCapture
import androidx.camera.extensions.ExtensionMode

class CameraPrefs(context: Context) {
    private val p = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    var photoToWebp: Boolean
        get() = p.getBoolean("webp", true); set(v) = p.edit().putBoolean("webp", v).apply()
    var compressVideo: Boolean
        get() = p.getBoolean("hevc", true); set(v) = p.edit().putBoolean("hevc", v).apply()
    var keepOriginals: Boolean
        get() = p.getBoolean("keep", false); set(v) = p.edit().putBoolean("keep", v).apply()
    var video4k: Boolean
        get() = p.getBoolean("4k", true); set(v) = p.edit().putBoolean("4k", v).apply()
    var fps60: Boolean
        get() = p.getBoolean("60fps", false); set(v) = p.edit().putBoolean("60fps", v).apply()
    var stabilize: Boolean
        get() = p.getBoolean("stab", true); set(v) = p.edit().putBoolean("stab", v).apply()
    var hdrVideo: Boolean
        get() = p.getBoolean("hdr10", false); set(v) = p.edit().putBoolean("hdr10", v).apply()

    /** ExtensionMode.NONE / HDR / NIGHT / AUTO */
    var photoEffect: Int
        get() = p.getInt("effect", ExtensionMode.NONE); set(v) = p.edit().putInt("effect", v).apply()
    var flash: Int
        get() = p.getInt("flash", ImageCapture.FLASH_MODE_OFF); set(v) = p.edit().putInt("flash", v).apply()
}
