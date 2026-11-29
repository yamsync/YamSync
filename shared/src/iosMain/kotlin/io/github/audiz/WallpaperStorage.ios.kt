@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.audiz

import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFURLCreateFromFileSystemRepresentation
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFNumberIntType
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithURL
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation

private fun wallpaperDirectory(): String? =
    NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String

internal actual fun loadCustomWallpaper(): ByteArray? {
    val directory = wallpaperDirectory() ?: return null
    return NSData.dataWithContentsOfFile("$directory/wallpaper.jpg")?.toByteArray()
}

internal actual fun importCustomWallpaper(source: String): ByteArray? {
    val directory = wallpaperDirectory() ?: return null
    val image = wallpaperJpeg(source) ?: return null
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)) {
        return null
    }
    if (!image.writeToFile("$directory/wallpaper.jpg", atomically = true)) return null
    return image.toByteArray()
}

private fun wallpaperJpeg(path: String): NSData? = memScoped {
    val pathBytes = path.encodeToByteArray()
    if (pathBytes.isEmpty()) return null
    val url = pathBytes.usePinned {
        CFURLCreateFromFileSystemRepresentation(null, it.addressOf(0).reinterpret(), pathBytes.size.toLong(), false)
    } ?: return null
    val source = try {
        CGImageSourceCreateWithURL(url, null)
    } finally {
        CFRelease(url)
    } ?: return null
    try {
        val size = alloc<IntVar>().apply { value = WALLPAPER_MAX_SIDE }
        val limit = CFNumberCreate(null, kCFNumberIntType, size.ptr) ?: return null
        try {
            val options = CFDictionaryCreateMutable(null, 3, null, null) ?: return null
            try {
                CFDictionarySetValue(options, kCGImageSourceCreateThumbnailFromImageAlways, kCFBooleanTrue)
                CFDictionarySetValue(options, kCGImageSourceCreateThumbnailWithTransform, kCFBooleanTrue)
                CFDictionarySetValue(options, kCGImageSourceThumbnailMaxPixelSize, limit)
                val thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0uL, options) ?: return null
                try {
                    UIImageJPEGRepresentation(UIImage.imageWithCGImage(thumbnail), 0.88)
                } finally {
                    CFRelease(thumbnail)
                }
            } finally {
                CFRelease(options)
            }
        } finally {
            CFRelease(limit)
        }
    } finally {
        CFRelease(source)
    }
}
