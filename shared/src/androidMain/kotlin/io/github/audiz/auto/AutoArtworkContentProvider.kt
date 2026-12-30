package io.github.audiz.auto

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.shared.R
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal enum class AutoIcon(
    val key: String,
    @DrawableRes val drawableRes: Int,
    @ColorInt val backgroundColor: Int,
    @ColorInt val iconTint: Int = Color.WHITE,
) {
    HOME("home", R.drawable.ic_auto_tab_home, 0xFF232730.toInt()),
    WAVES("waves", R.drawable.ic_auto_tab_waves, 0xFF5B3CE6.toInt()),
    OUR_WAVE("our_wave", R.drawable.ic_auto_discover, 0xFF7B2FF7.toInt()),
    OFFLINE_WAVE("offline_wave", R.drawable.ic_auto_offline, 0xFF1E7E6C.toInt()),
    DISCOVER("discover", R.drawable.ic_auto_discover, 0xFF2F6FED.toInt()),
    SCENE("scene", R.drawable.ic_auto_tab_waves, 0xFF9C36B5.toInt()),
    PLAY("play", R.drawable.ic_auto_play, 0xFF2A2E39.toInt(), 0xFFFFCC00.toInt()),
    SHUFFLE("shuffle", R.drawable.ic_auto_shuffle, 0xFF2A2E39.toInt(), 0xFFFFCC00.toInt()),
    LIKES("likes", R.drawable.ic_notification_heart_filled, 0xFFC92A49.toInt()),
    HISTORY("history", R.drawable.ic_auto_history, 0xFF34495E.toInt()),
    DOWNLOADED("downloaded", R.drawable.ic_auto_downloaded, 0xFF1F6E50.toInt()),
    QUEUE("queue", R.drawable.ic_auto_queue, 0xFF3B4252.toInt()),
    PLAYLIST("playlist", R.drawable.ic_auto_playlist, 0xFF2D3548.toInt()),
    FOLDER("folder", R.drawable.ic_auto_folder, 0xFF4A3F35.toInt(), 0xFFFFCC00.toInt()),
    ALBUM("album", R.drawable.ic_auto_album, 0xFF3A2D4F.toInt()),
    CHART("chart", R.drawable.ic_auto_chart, 0xFFD9480F.toInt()),
    ARTIST("artist", R.drawable.ic_auto_artist, 0xFF2B4C7E.toInt()),
    CONTINUE("continue", R.drawable.ic_auto_play, 0xFFFFCC00.toInt(), 0xFF121212.toInt()),
    ;

    companion object {
        private val byKey = entries.associateBy { it.key }
        fun fromKey(key: String?): AutoIcon? = if (key == null) null else byKey[key]
    }
}

internal sealed interface ArtworkSource {
    data class RemoteUrl(val url: String) : ArtworkSource
    data class LocalFile(val filePath: String) : ArtworkSource
}

internal object AutoArtworkRegistry {
    private const val MAX_REGISTRY_ENTRIES = 1500
    private const val MAX_DISK_CACHE_FILES = 200
    private const val MAX_ARTWORK_DIM_PX = 512
    private const val FETCH_TIMEOUT_MS = 4_000L

    private val lock = Any()
    private val sources = object : LinkedHashMap<String, ArtworkSource>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArtworkSource>?): Boolean =
            size > MAX_REGISTRY_ENTRIES
    }
    private val currentArtworkGen = AtomicLong(1L)

    fun authority(context: Context): String = "${context.packageName}.auto.artwork"

    fun tabResourceUri(context: Context, @DrawableRes drawableRes: Int): Uri {
        val resources = context.resources
        return Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath(resources.getResourceTypeName(drawableRes))
            .appendPath(resources.getResourceEntryName(drawableRes))
            .build()
    }

    fun iconUri(context: Context, icon: AutoIcon): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_CONTENT)
        .authority(authority(context))
        .appendPath("icon")
        .appendPath(icon.key)
        .build()

    fun bumpCurrentArtworkGeneration(): Long = currentArtworkGen.incrementAndGet()

    fun currentArtworkUri(context: Context): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_CONTENT)
        .authority(authority(context))
        .appendPath("current")
        .appendPath(currentArtworkGen.get().toString())
        .build()

    fun registerCoverUri(context: Context, rawCoverUri: String?, trackId: String? = null): Uri? {
        val source = resolveSource(rawCoverUri, trackId) ?: return null
        val token = sha256Short(
            when (source) {
                is ArtworkSource.RemoteUrl -> "url:${source.url}"
                is ArtworkSource.LocalFile -> "local:${source.filePath}"
            }
        )
        synchronized(lock) {
            sources[token] = source
        }
        return Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(authority(context))
            .appendPath("art")
            .appendPath(token)
            .build()
    }

    internal fun lookup(token: String): ArtworkSource? = synchronized(lock) { sources[token] }

    internal fun resolveToCacheFile(context: Context, token: String): File? {
        val source = lookup(token) ?: return null
        val cacheDir = File(context.cacheDir, "auto_artwork").apply { if (!exists()) mkdirs() }
        val targetFile = File(cacheDir, "$token.jpg")
        if (targetFile.exists() && targetFile.length() > 0L) {
            targetFile.setLastModified(System.currentTimeMillis())
            return targetFile
        }

        val bitmap = loadSourceBitmap(source) ?: return null
        return writeBitmapToCache(bitmap, targetFile, cacheDir, recycleAfter = true)
    }

    internal fun resolveCurrentBitmapFile(context: Context): File? {
        val bitmap = MediaPlaybackBridge.currentArtworkBitmap
        if (bitmap != null && !bitmap.isRecycled) {
            val cacheDir = File(context.cacheDir, "auto_artwork").apply { if (!exists()) mkdirs() }
            val targetFile = File(cacheDir, "current_${currentArtworkGen.get()}.jpg")
            if (targetFile.exists() && targetFile.length() > 0L) return targetFile
            return writeBitmapToCache(bitmap, targetFile, cacheDir, recycleAfter = false)
        }
        val coverUri = MediaPlaybackBridge.currentCoverUri
        val trackId = MediaPlaybackBridge.currentTrackId
        val fallback = resolveSource(coverUri, trackId) ?: return null
        val token = sha256Short(
            when (fallback) {
                is ArtworkSource.RemoteUrl -> "url:${fallback.url}"
                is ArtworkSource.LocalFile -> "local:${fallback.filePath}"
            }
        )
        synchronized(lock) { sources[token] = fallback }
        return resolveToCacheFile(context, token)
    }

    internal fun resolveIconFile(context: Context, icon: AutoIcon): File? {
        val cacheDir = File(context.cacheDir, "auto_artwork_icons").apply { if (!exists()) mkdirs() }
        val targetFile = File(cacheDir, "v1_${icon.key}.png")
        if (targetFile.exists() && targetFile.length() > 0L) return targetFile

        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = icon.backgroundColor
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 32f, 32f, paint)
            val drawable = ContextCompat.getDrawable(context, icon.drawableRes)?.mutate()
            if (drawable != null) {
                DrawableCompat.setTint(drawable, icon.iconTint)
                val pad = (size * 0.24f).toInt()
                drawable.setBounds(pad, pad, size - pad, size - pad)
                drawable.draw(canvas)
            }
            val tmp = File(cacheDir, "${targetFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            return targetFile
        } catch (t: Throwable) {
            AppLogger.w("AutoArtwork", "Failed to render icon ${icon.key}: ${t.message}")
            return null
        } finally {
            bmp.recycle()
        }
    }

    internal fun loadBitmapForUri(context: Context, uri: Uri): Bitmap? {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == authority(context)) {
            val segments = uri.pathSegments
            if (segments.size >= 2) {
                return when (segments[0]) {
                    "current" -> {
                        val live = MediaPlaybackBridge.currentArtworkBitmap
                        if (live != null && !live.isRecycled) {
                            live.copy(live.config ?: Bitmap.Config.ARGB_8888, false)
                        } else {
                            resolveCurrentBitmapFile(context)?.let { BitmapFactory.decodeFile(it.absolutePath) }
                        }
                    }
                    "art" -> resolveToCacheFile(context, segments[1])?.let { BitmapFactory.decodeFile(it.absolutePath) }
                    "icon" -> AutoIcon.fromKey(segments[1])?.let { icon ->
                        resolveIconFile(context, icon)?.let { BitmapFactory.decodeFile(it.absolutePath) }
                    }
                    else -> null
                }
            }
        }
        if (uri.scheme == ContentResolver.SCHEME_ANDROID_RESOURCE) {
            val stream = try {
                context.contentResolver.openInputStream(uri)
            } catch (_: Throwable) {
                null
            }
            return stream?.use { BitmapFactory.decodeStream(it) }
        }
        if (uri.scheme == "http" || uri.scheme == "https") {
            return loadSourceBitmap(ArtworkSource.RemoteUrl(uri.toString()))
        }
        return null
    }

    private fun resolveSource(rawCoverUri: String?, trackId: String?): ArtworkSource? {
        val cleanCover = rawCoverUri?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanCover != null) {
            if (cleanCover.startsWith("local:") || cleanCover.startsWith("file://") || cleanCover.startsWith("/")) {
                val path = cleanCover.removePrefix("local:").removePrefix("file://")
                if (path.isNotBlank()) return ArtworkSource.LocalFile(path)
            } else {
                val formatted = CoverImageLoader.formatCoverUrl(cleanCover, 400)
                if (!formatted.isNullOrBlank()) {
                    if (formatted.startsWith("file://")) {
                        return ArtworkSource.LocalFile(formatted.removePrefix("file://"))
                    }
                    if (CoverImageLoader.isCoverUriAllowed(cleanCover)) {
                        return ArtworkSource.RemoteUrl(formatted)
                    }
                }
            }
        }
        if (trackId?.startsWith("local:") == true) {
            val path = trackId.removePrefix("local:")
            if (path.isNotBlank()) return ArtworkSource.LocalFile(path)
        }
        return null
    }

    private fun loadSourceBitmap(source: ArtworkSource): Bitmap? {
        return when (source) {
            is ArtworkSource.LocalFile -> loadLocalBitmap(source.filePath)
            is ArtworkSource.RemoteUrl -> loadRemoteBitmap(source.url)
        }
    }

    private fun loadLocalBitmap(path: String): Bitmap? {
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null
        val ext = file.extension.lowercase()
        if (ext in IMAGE_EXTENSIONS) {
            return decodeDownsampled(file.readBytes())
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val embedded = retriever.embeddedPicture ?: return null
            decodeDownsampled(embedded)
        } catch (_: Throwable) {
            null
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }
    }

    private fun loadRemoteBitmap(url: String): Bitmap? {
        val repo = CoverImageLoader.repository ?: run {
            try {
                MediaPlaybackBridge.ensureControllerInitialized?.invoke()
            } catch (_: Throwable) {}
            CoverImageLoader.repository
        } ?: return null
        val bytes = try {
            runBlocking {
                withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    repo.fetchImageBytes(url)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (bytes == null || bytes.isEmpty()) return null
        return decodeDownsampled(bytes)
    }

    private fun decodeDownsampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while ((bounds.outWidth / sample) > MAX_ARTWORK_DIM_PX * 2 ||
            (bounds.outHeight / sample) > MAX_ARTWORK_DIM_PX * 2
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (decoded.width <= MAX_ARTWORK_DIM_PX && decoded.height <= MAX_ARTWORK_DIM_PX) {
            return decoded
        }
        val scale = MAX_ARTWORK_DIM_PX.toFloat() / maxOf(decoded.width, decoded.height)
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun writeBitmapToCache(
        bitmap: Bitmap,
        targetFile: File,
        cacheDir: File,
        recycleAfter: Boolean,
    ): File? {
        return try {
            val tmp = File(cacheDir, "${targetFile.name}.${Thread.currentThread().id}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            trimDiskCacheIfNeeded(cacheDir)
            targetFile
        } catch (t: Throwable) {
            AppLogger.w("AutoArtwork", "Cache write failed: ${t.message}")
            null
        } finally {
            if (recycleAfter && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun trimDiskCacheIfNeeded(cacheDir: File) {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
        if (files.size <= MAX_DISK_CACHE_FILES) return
        files.sortBy { it.lastModified() }
        val toDelete = files.size - MAX_DISK_CACHE_FILES
        for (i in 0 until toDelete) {
            files[i].delete()
        }
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )
}

class AutoArtworkContentProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("Read-only artwork provider")
        }
        val appContext = context?.applicationContext ?: throw FileNotFoundException("No context")
        val segments = uri.pathSegments
        if (segments.size < 2) throw FileNotFoundException("Invalid artwork URI: $uri")

        val file = when (segments[0]) {
            "icon" -> {
                val icon = AutoIcon.fromKey(segments[1])
                    ?: throw FileNotFoundException("Unknown icon: ${segments[1]}")
                AutoArtworkRegistry.resolveIconFile(appContext, icon)
            }
            "current" -> AutoArtworkRegistry.resolveCurrentBitmapFile(appContext)
            "art" -> AutoArtworkRegistry.resolveToCacheFile(appContext, segments[1])
            else -> null
        } ?: throw FileNotFoundException("Artwork unavailable for $uri")

        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = when (uri.pathSegments.firstOrNull()) {
        "icon" -> "image/png"
        else -> "image/jpeg"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

@OptIn(UnstableApi::class)
internal class AutoBitmapLoader(private val context: Context) : BitmapLoader {

    private val executor = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(3))

    override fun supportsMimeType(mimeType: String): Boolean = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = executor.submit<Bitmap> {
        BitmapFactory.decodeByteArray(data, 0, data.size)
            ?: throw IllegalArgumentException("Failed to decode artwork bytes")
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = executor.submit<Bitmap> {
        AutoArtworkRegistry.loadBitmapForUri(context, uri)
            ?: throw FileNotFoundException("Unable to load bitmap for $uri")
    }

    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        val data = metadata.artworkData
        if (data != null) return decodeBitmap(data)
        val uri = metadata.artworkUri ?: return null
        return loadBitmap(uri)
    }

    fun release() {
        executor.shutdownNow()
    }
}
