package com.memcplay.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** Small preview pictures for library rows, kept in memory and on disk. */
object Thumbnails {
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** Videos this app's decoder can't read; don't try them again this session. */
    private val failed = mutableSetOf<String>()
    private val limit = Semaphore(2)

    private fun file(context: Context, item: MediaItem) =
        File(File(context.cacheDir, "thumbs").apply { mkdirs() }, "${item.id}.jpg")

    fun cached(item: MediaItem): Bitmap? = memory.get(item.id)

    /** Puts a ready picture in the memory cache (used by the screenshot tests). */
    fun put(id: String, bitmap: Bitmap) { memory.put(id, bitmap) }

    suspend fun load(context: Context, item: MediaItem): Bitmap? {
        if (item.source != MediaItem.Source.FILE) return null
        memory.get(item.id)?.let { return it }
        if (item.id in failed) return null
        return withContext(Dispatchers.IO) {
            limit.withPermit {
                val disk = file(context, item)
                val fromDisk = if (disk.exists()) BitmapFactory.decodeFile(disk.path) else null
                val bitmap = fromDisk ?: make(context, item)?.also { bmp ->
                    runCatching { disk.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) } }
                }
                if (bitmap != null) memory.put(item.id, bitmap) else synchronized(failed) { failed += item.id }
                bitmap
            }
        }
    }

    private fun make(context: Context, item: MediaItem): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, item.uri)
            val frame = if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 400, 400)
            } else {
                retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return null
            val scale = 400f / maxOf(frame.width, frame.height)
            if (scale < 1f) {
                Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt(), (frame.height * scale).toInt(), true)
            } else frame
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun forget(context: Context, item: MediaItem) {
        memory.remove(item.id)
        file(context, item).delete()
    }
}
