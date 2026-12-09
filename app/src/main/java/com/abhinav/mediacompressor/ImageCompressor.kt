package com.abhinav.mediacompressor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.File

/**
 * Android port of convert_image_to_webp():
 *  - lossy WebP, quality 90
 *  - alpha channel kept (decoded as ARGB_8888, the RGBA equivalent)
 *  - ICC profile kept (the bitmap keeps its colour space and Android embeds it)
 *  - EXIF copied across
 *  - images over WebP's 16383 px limit fail -> the original is left untouched
 *
 * Differences forced by Android's encoder:
 *  - "method" and "alpha_quality" are not exposed by Bitmap.compress
 *  - EXIF rotation is applied to the pixels and Orientation is reset to normal,
 *    so the picture never shows up sideways.
 *  - the original is NOT deleted; the WebP is saved as a new file.
 */
object ImageCompressor {

    private const val WEBP_QUALITY = 90
    private const val WEBP_MAX_DIMENSION = 16383

    class TooLargeException(w: Int, h: Int) :
        Exception("${w}x$h exceeds WebP's $WEBP_MAX_DIMENSION px limit – original kept")

    /** Returns the WebP written into [outFile]. Throws on failure. */
    fun convertToWebp(context: Context, source: Uri, outFile: File): File {
        val resolver = context.contentResolver

        val decoderSource = ImageDecoder.createSource(resolver, source)
        val bitmap = ImageDecoder.decodeBitmap(decoderSource) { decoder, info, _ ->
            val size = info.size
            if (size.width > WEBP_MAX_DIMENSION || size.height > WEBP_MAX_DIMENSION) {
                throw TooLargeException(size.width, size.height)
            }
            // Software ARGB_8888 = RGBA with full alpha, like im.convert("RGBA")
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isUnpremultipliedRequired = false
        }

        try {
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP // lossy when quality < 100
            }
            outFile.outputStream().buffered().use { out ->
                if (!bitmap.compress(format, WEBP_QUALITY, out)) {
                    throw IllegalStateException("WebP encoder failed")
                }
            }
        } finally {
            bitmap.recycle()
        }

        copyExif(context, source, outFile)
        return outFile
    }

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
    )

    /** Best effort, like the Python version: a missing/unreadable EXIF is not an error. */
    private fun copyExif(context: Context, source: Uri, target: File) {
        try {
            val src = context.contentResolver.openInputStream(source)?.use { ExifInterface(it) }
                ?: return
            val dst = ExifInterface(target.absolutePath)
            var copied = 0
            for (tag in EXIF_TAGS) {
                src.getAttribute(tag)?.let { dst.setAttribute(tag, it); copied++ }
            }
            if (copied == 0) return
            // Pixels are already upright (ImageDecoder applied the rotation)
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.saveAttributes()
        } catch (_: Exception) {
            // ignore – the WebP itself is fine
        }
    }
}
