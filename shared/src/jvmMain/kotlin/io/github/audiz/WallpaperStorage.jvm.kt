package io.github.audiz

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO
import kotlin.math.roundToInt

private fun wallpaperFile() = File(System.getProperty("user.home", "."), ".yamsync/wallpaper.jpg")

internal actual fun loadCustomWallpaper(): ByteArray? =
    wallpaperFile().takeIf { it.isFile }?.readBytes()

internal actual fun importCustomWallpaper(source: String): ByteArray? {
    val input = ImageIO.createImageInputStream(File(source)) ?: return null
    val bytes = input.use {
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            val longestSide = maxOf(width, height)
            val sample = (longestSide / WALLPAPER_MAX_SIDE).coerceAtLeast(1)
            val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
            val image = reader.read(0, params)
            val scale = (WALLPAPER_MAX_SIDE.toDouble() / longestSide).coerceAtMost(1.0)
            val target = BufferedImage(
                (width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1),
                BufferedImage.TYPE_INT_RGB,
            )
            val graphics = target.createGraphics()
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                graphics.drawImage(image, 0, 0, target.width, target.height, null)
            } finally {
                graphics.dispose()
                image.flush()
            }
            ByteArrayOutputStream().use { output ->
                if (!ImageIO.write(target, "jpg", output)) return null
                output.toByteArray()
            }
        } finally {
            reader.dispose()
        }
    }

    val target = wallpaperFile()
    Files.createDirectories(target.parentFile.toPath())
    val temp = Files.createTempFile(target.parentFile.toPath(), "wallpaper-", ".jpg")
    try {
        Files.write(temp, bytes)
        try {
            Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
    return bytes
}
