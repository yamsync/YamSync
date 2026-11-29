package io.github.audiz

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

private fun wallpaperFile() = AtomicFile(File(AppContextHolder.appContext.filesDir, "wallpaper.jpg"))

internal actual fun loadCustomWallpaper(): ByteArray? {
    val file = wallpaperFile()
    return if (file.baseFile.isFile) file.readFully() else null
}

internal actual fun importCustomWallpaper(source: String): ByteArray? {
    val resolver = AppContextHolder.appContext.contentResolver
    val uri = Uri.parse(source)
    val bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            val scale = (WALLPAPER_MAX_SIDE.toDouble() / maxOf(width, height)).coerceAtMost(1.0)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(
                (width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1),
            )
        }
    } else {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null
        val scale = (WALLPAPER_MAX_SIDE.toDouble() / maxOf(width, height)).coerceAtMost(1.0)
        options.inJustDecodeBounds = false
        options.inSampleSize = Integer.highestOneBit((maxOf(width, height) / WALLPAPER_MAX_SIDE).coerceAtLeast(1))
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
        if (decoded !== scaled) decoded.recycle()
        scaled
    }

    val bytes = try {
        ByteArrayOutputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)) return null
            output.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
    val file = wallpaperFile()
    val output = file.startWrite()
    try {
        output.write(bytes)
        file.finishWrite(output)
    } catch (error: Exception) {
        file.failWrite(output)
        throw error
    }
    return bytes
}
